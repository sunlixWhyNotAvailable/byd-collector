package com.bydcollector.collector.direct;

import android.os.Handler;
import android.os.IBinder;
import android.os.SystemClock;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

/** Runtime coordinator. Vendor calls stay on the prepared daemon Looper; filesystem work does not. */
final class HelperDualStreamRuntime implements AutoCloseable {
    static final long POLL_INTERVAL_MS = 500L;
    private static final long TICK_MS = 100L;

    private final Handler ownerHandler;
    private final VendorReadScheduler vendor;
    private final HelperStreamRuntimeState state = new HelperStreamRuntimeState();
    private final ThreadPoolExecutor orchestration;
    private final ThreadPoolExecutor persistence;
    private final List<CollectorHelperDaemon.Address> mainRows;
    private final List<CollectorHelperDaemon.Address> secondaryRows;
    private final String mainCatalogVersion;
    private final String secondaryCatalogVersion;
    private final String bootId;
    private final String helperGeneration;
    private final TelemetryWorkerSpool mainSpool;
    private final SecondaryTelemetrySpool secondarySpool;
    private final CollectorHelperDaemon.ScalarReader scalarReader;
    private final CollectorHelperDaemon.NativeReader nativeReader;
    private final HelperWakeLockController wakeLock;
    private final HelperDiagnostics diagnostics;
    private final CallbackSpoolBinder callbackTransport;
    private final HelperCallbackController callbacks;
    private final Object monitor = new Object();
    private final Object callbackPlanLock = new Object();
    private final Runnable tick = this::tick;

    private volatile boolean closed;
    private volatile boolean ownerStopDrainAllowed;
    private volatile boolean callbackWorkersStopped;
    private boolean wakeAutonomous;
    private boolean mainInFlight;
    private boolean businessSeedInFlight;
    private volatile long businessNextAt;
    private boolean secondaryInFlight;
    private boolean mainPersisting;
    private boolean secondaryPersisting;
    private long mainSequence;
    private long secondarySequence;
    private String secondaryGapId;
    private long secondaryGapGeneration = -1L;
    private volatile long mainNextAt;
    private volatile long secondaryNextAt;
    private long nextCallbackDiagnosticsAt;
    private long nextErrorLogAt;
    private String lastError;
    private long repeatedErrors;

    HelperDualStreamRuntime(
        Handler ownerHandler,
        List<CollectorHelperDaemon.Address> mainRows,
        List<CollectorHelperDaemon.Address> secondaryRows,
        String mainCatalogVersion,
        String secondaryCatalogVersion,
        String bootId,
        String helperGeneration,
        TelemetryWorkerSpool mainSpool,
        SecondaryTelemetrySpool secondarySpool,
        CollectorHelperDaemon.ScalarReader scalarReader,
        CollectorHelperDaemon.NativeReader nativeReader,
        CallbackSpoolBinder callbackTransport,
        HelperWakeLockController wakeLock,
        HelperDiagnostics diagnostics
    ) {
        this.ownerHandler = ownerHandler;
        this.vendor = new VendorReadScheduler(ownerHandler);
        this.mainRows = mainRows;
        this.secondaryRows = secondaryRows;
        this.mainCatalogVersion = mainCatalogVersion;
        this.secondaryCatalogVersion = secondaryCatalogVersion;
        this.bootId = bootId;
        this.helperGeneration = helperGeneration;
        this.mainSpool = mainSpool;
        this.secondarySpool = secondarySpool;
        this.scalarReader = scalarReader;
        this.nativeReader = nativeReader;
        this.callbackTransport = callbackTransport;
        this.wakeLock = wakeLock;
        this.diagnostics = diagnostics;
        this.diagnostics.callbackTransport(callbackTransport);
        this.orchestration = new ThreadPoolExecutor(
            2, 2, 0L, TimeUnit.MILLISECONDS,
            new ArrayBlockingQueue<Runnable>(4),
            runnable -> {
                Thread thread = new Thread(runnable, "byd-helper-read-orchestration");
                thread.setDaemon(true);
                return thread;
            },
            new ThreadPoolExecutor.AbortPolicy()
        );
        this.persistence = new ThreadPoolExecutor(
            1, 1, 0L, TimeUnit.MILLISECONDS,
            new ArrayBlockingQueue<Runnable>(4),
            runnable -> {
                Thread thread = new Thread(runnable, "byd-helper-persistence");
                thread.setDaemon(true);
                return thread;
            },
            new ThreadPoolExecutor.AbortPolicy()
        );
        HelperCallbackController.Platform callbackPlatform;
        AutoserviceConnection connection = scalarReader instanceof AutoserviceConnection
            ? (AutoserviceConnection) scalarReader : null;
        try {
            Object manager = nativeReader instanceof CollectorHelperDaemon.NativeArrayReader
                ? ((CollectorHelperDaemon.NativeArrayReader) nativeReader).manager() : null;
            callbackPlatform = manager == null
                ? new HelperCallbackController.Platform(connection, vendor)
                : new HelperCallbackController.Platform(manager, vendor, connection);
        } catch (Throwable error) {
            callbackPlatform = new HelperCallbackController.Platform(connection, vendor);
            noteError("callback platform unavailable: " + describe(error));
        }
        boolean canFd = com.bydcollector.collector.data.debug.DirectDebugParameterAsset.SOURCE_VERSION
            .equals(secondaryCatalogVersion);
        this.callbacks = new HelperCallbackController(bootId, helperGeneration, mainRows, secondaryRows, canFd,
            callbackPlatform, new HelperCallbackController.Host() {
                @Override public boolean appOwns(int stream) { return callbackUsesLiveMemory(stream); }
                @Override public boolean captureAllowed(int stream) {
                    return state.callbackCaptureAllowed(stream, SystemClock.elapsedRealtime());
                }
                @Override public boolean publishingHeld(int stream) {
                    return state.callbackPublishingHeld(stream, SystemClock.elapsedRealtime());
                }
                @Override public long liveBytes(int stream) { return callbackLiveRetainedBytes(callbackTransport, stream); }
                @Override public CallbackSpool.AppendResult deliver(TelemetryCallbackBatch batch) {
                    return deliverCallbackBatch(callbackTransport, batch);
                }
                @Override public CallbackSpool.AppendResult spill(int stream) { return callbackTransport.spill(stream); }
                @Override public void recordLoss(int stream, TelemetryCallbackQueue.Loss loss) {
                    recordCallbackLoss(callbackTransport, stream, loss);
                }
                @Override public void recordLostBatch(TelemetryCallbackBatch batch, String reason, Throwable cause) {
                    callbackTransport.recordLostBatch(batch, reason, cause);
                }
                @Override public void noteError(String message) { HelperDualStreamRuntime.this.noteError(message); }
                @Override public void noteContext(String event, String message) { diagnostics.context(event, message); }
            });
        if (scalarReader instanceof AutoserviceConnection) {
            callbacks.attachAutoservice((AutoserviceConnection) scalarReader);
        }
    }

    void start() {
        refreshCallbackPlan();
        ownerHandler.removeCallbacks(tick);
        ownerHandler.post(tick);
    }

    HelperStreamRuntimeState.ControlResult control(
        int action, String nonce, long token, int stream, long epoch, int value
    ) {
        long now = SystemClock.elapsedRealtime();
        if (action == CollectorHelperProtocol.CONTROL_CLAIM) {
            HelperStreamRuntimeState.ControlResult result = state.claim(nonce, value, now);
            if (result.status == CollectorHelperProtocol.STATUS_OK) {
                refreshCallbackPlan();
            }
            signalChanged();
            return result;
        }
        if (action == CollectorHelperProtocol.CONTROL_SET_DESIRED) {
            HelperStreamRuntimeState.ControlResult result = state.setDesired(token, stream, epoch, value, now);
            if (result.status == CollectorHelperProtocol.STATUS_OK) {
                refreshCallbackPlan();
                if (value == 0) callbacks.quiesce(stream, 5_000L);
            }
            signalChanged();
            return result;
        }
        if (action == CollectorHelperProtocol.CONTROL_RENEW) {
            HelperStreamRuntimeState.ControlResult result = state.renew(token, stream, epoch, now);
            signalChanged();
            return result;
        }
        if (action == CollectorHelperProtocol.CONTROL_SET_AUTONOMY) {
            HelperStreamRuntimeState.ControlResult result = state.setAutonomyAllowed(token, stream, epoch, value, now);
            if (result.status == CollectorHelperProtocol.STATUS_OK) refreshCallbackPlan();
            signalChanged();
            return result;
        }
        if (action == CollectorHelperProtocol.CONTROL_PAUSE_FENCE) {
            HelperStreamRuntimeState.ControlResult begun = state.beginPause(token, stream, epoch, now);
            if (begun.status != CollectorHelperProtocol.STATUS_OK) return begun;
            refreshCallbackPlan();
            if (!callbacks.quiesce(stream, 5_000L)) {
                state.cancelPause(token, stream, epoch);
                refreshCallbackPlan();
                return state.fenceFailure(token, stream, epoch, SystemClock.elapsedRealtime(),
                    "callback pause fence interrupted");
            }
            signalChanged();
            if (!awaitSettled(stream, token, epoch)) {
                state.cancelPause(token, stream, epoch);
                refreshCallbackPlan();
                return state.fenceFailure(
                    token, stream, epoch, SystemClock.elapsedRealtime(), "pause fence interrupted");
            }
            HelperStreamRuntimeState.ControlResult result =
                state.completePause(token, stream, epoch, SystemClock.elapsedRealtime());
            refreshCallbackPlan();
            return result;
        }
        if (action == CollectorHelperProtocol.CONTROL_RESUME) {
            HelperStreamRuntimeState.ControlResult result = state.resume(token, stream, epoch, now);
            if (result.status == CollectorHelperProtocol.STATUS_OK) refreshCallbackPlan();
            signalChanged();
            return result;
        }
        return new HelperStreamRuntimeState.ControlResult(
            CollectorHelperProtocol.STATUS_INVALID_REQUEST,
            state.snapshot(0, now).controllerToken,
            state.snapshot(0, now).mainEpoch,
            state.snapshot(0, now).secondaryEpoch,
            0L,
            "invalid control action"
        );
    }

    CollectorHelperDaemon.BatchResult readMain(
        long token, long epoch, List<CollectorHelperDaemon.Address> rows
    ) {
        long now = SystemClock.elapsedRealtime();
        int access = state.authorizeLive(token, CollectorHelperProtocol.STREAM_MAIN, epoch, now);
        if (access != CollectorHelperProtocol.STATUS_OK) return rejected(rows.size(), access, "main stream unavailable");
        synchronized (monitor) {
            if (mainInFlight || mainPersisting) {
                return CollectorHelperDaemon.BatchResult.replayPending(rows.size(),
                    "app-gap spool or persistence pending; replay before live read");
            }
            mainInFlight = true;
        }
        if (hasMainBacklog()) {
            finish(CollectorHelperProtocol.STREAM_MAIN, false);
            return CollectorHelperDaemon.BatchResult.replayPending(rows.size(),
                "app-gap spool pending; replay before live read");
        }
        long generation = state.workGeneration(CollectorHelperProtocol.STREAM_MAIN, now);
        try {
            return vendor.call(true, () -> {
                int current = state.authorizeLive(token, CollectorHelperProtocol.STREAM_MAIN, epoch,
                    SystemClock.elapsedRealtime());
                if (current != CollectorHelperProtocol.STATUS_OK) {
                    return rejected(rows.size(), current, "main read canceled");
                }
                if (generation != state.workGeneration(CollectorHelperProtocol.STREAM_MAIN,
                    SystemClock.elapsedRealtime())) {
                    return rejected(rows.size(), CollectorHelperProtocol.STATUS_REPLAY_PENDING,
                        "main read canceled");
                }
                return callbacks.readHybrid(CollectorHelperProtocol.STREAM_MAIN, rows, false,
                    selected -> runMeasuredRead(CollectorHelperProtocol.STREAM_MAIN, selected));
            });
        } catch (Throwable error) {
            return rejected(rows.size(), CollectorHelperProtocol.STATUS_READ_ERROR, describe(error));
        } finally {
            finish(CollectorHelperProtocol.STREAM_MAIN, false);
        }
    }

    CollectorHelperDaemon.ReadValue readDiagnostic(CollectorHelperDaemon.Address address) {
        try {
            return vendor.call(true, () -> scalarReader.read(address));
        } catch (Throwable error) {
            return CollectorHelperDaemon.ReadValue.error(
                CollectorHelperProtocol.STATUS_READ_ERROR, describe(error));
        }
    }

    CollectorHelperDaemon.BatchResult readKpi(List<CollectorHelperDaemon.Address> rows) {
        try {
            return vendor.call(true, () -> CollectorHelperDaemon.BatchEngine.run(rows, scalarReader, nativeReader));
        } catch (Throwable error) {
            return rejected(rows.size(), CollectorHelperProtocol.STATUS_READ_ERROR, describe(error));
        }
    }

    HelperCallbackController.KpiSubscription subscribeKpi(IBinder listener) {
        return callbacks.subscribeKpi(listener);
    }

    HelperCallbackController.KpiSnapshot drainKpi(long subscriptionId) {
        return callbacks.drainKpi(subscriptionId);
    }

    HelperCallbackController.KpiActionResult unsubscribeKpi(long subscriptionId) {
        return callbacks.unsubscribeKpi(subscriptionId);
    }

    CollectorHelperDaemon.BatchResult readSecondary(long token, long epoch, String catalogVersion) {
        if (!secondaryCatalogVersion.equals(catalogVersion)) {
            return rejected(secondaryRows.size(), CollectorHelperProtocol.STATUS_INVALID_REQUEST,
                "secondary catalog mismatch");
        }
        long now = SystemClock.elapsedRealtime();
        int access = state.authorizeLive(token, CollectorHelperProtocol.STREAM_SECONDARY, epoch, now);
        if (access != CollectorHelperProtocol.STATUS_OK) {
            return rejected(secondaryRows.size(), access, "secondary stream unavailable");
        }
        synchronized (monitor) {
            if (secondaryInFlight || secondaryPersisting) {
                return rejected(secondaryRows.size(), CollectorHelperProtocol.STATUS_REPLAY_PENDING,
                    "secondary gap spool or persistence pending");
            }
            secondaryInFlight = true;
        }
        if (hasSecondaryBacklog()) {
            finish(CollectorHelperProtocol.STREAM_SECONDARY, false);
            return rejected(secondaryRows.size(), CollectorHelperProtocol.STATUS_REPLAY_PENDING,
                "secondary gap spool pending");
        }
        long generation = state.workGeneration(CollectorHelperProtocol.STREAM_SECONDARY, now);
        try {
            return readSecondaryChunk(() ->
                state.authorizeLive(token, CollectorHelperProtocol.STREAM_SECONDARY, epoch,
                    SystemClock.elapsedRealtime()) == CollectorHelperProtocol.STATUS_OK &&
                generation == state.workGeneration(CollectorHelperProtocol.STREAM_SECONDARY,
                    SystemClock.elapsedRealtime()));
        } catch (Canceled error) {
            return rejected(secondaryRows.size(), CollectorHelperProtocol.STATUS_REPLAY_PENDING, error.getMessage());
        } catch (Throwable error) {
            return rejected(secondaryRows.size(), CollectorHelperProtocol.STATUS_READ_ERROR, describe(error));
        } finally {
            finish(CollectorHelperProtocol.STREAM_SECONDARY, false);
        }
    }

    boolean replayAllowed(int stream) {
        long now = SystemClock.elapsedRealtime();
        return ownerStopDrainAllowed || !state.streamView(stream, SystemClock.elapsedRealtime()).desired
            ? state.replayAllowedDuringShutdown(stream)
            : state.replayAllowed(stream, now);
    }

    int authorizeCallbackTransport(long token, int stream, long epoch) {
        if (!CollectorHelperProtocol.isCallbackStream(stream)) return CollectorHelperProtocol.STATUS_INVALID_REQUEST;
        long now = SystemClock.elapsedRealtime();
        return ownerStopDrainAllowed || !state.streamView(stream, now).desired
            ? state.authorizeReplayDuringShutdown(token, stream, epoch, now)
            : state.authorizeReplay(token, stream, epoch, now);
    }

    long[] callbackContinuityFrontier(int stream) { return callbacks.continuityFrontier(stream); }

    /** Passive STEP2 ownership seam used by the future callback listener; it performs no capture. */
    boolean callbackUsesLiveMemory(int stream) {
        return state.replayAllowed(stream, SystemClock.elapsedRealtime());
    }

    /** Passive STEP2 ownership seam: an expired APP lease spills through that stream's existing root. */
    boolean callbackUsesGapSpool(int stream) {
        return state.fallbackAllowed(stream, SystemClock.elapsedRealtime());
    }

    CallbackSpool.AppendResult deliverCallbackBatch(CallbackSpoolBinder transport, TelemetryCallbackBatch batch) {
        if (transport == null || batch == null) throw new IllegalArgumentException("callback delivery is required");
        return transport.deliver(batch, callbackUsesLiveMemory(batch.stream));
    }

    void recordCallbackLoss(CallbackSpoolBinder transport, int stream, TelemetryCallbackQueue.Loss loss) {
        if (transport == null) throw new IllegalArgumentException("callback transport is required");
        transport.recordLoss(stream, loss);
    }

    long callbackLiveRetainedBytes(CallbackSpoolBinder transport, int stream) {
        if (transport == null) throw new IllegalArgumentException("callback transport is required");
        return transport.liveRetainedBytes(stream);
    }

    boolean barrierPending(int stream) {
        synchronized (monitor) {
            return stream == CollectorHelperProtocol.STREAM_BUSINESS ? businessSeedInFlight : stream == CollectorHelperProtocol.STREAM_MAIN
                ? mainInFlight || mainPersisting
                : secondaryInFlight || secondaryPersisting;
        }
    }

    private void tick() {
        if (closed) return;
        long now = SystemClock.elapsedRealtime();
        refreshCallbackPlan();
        if (now >= nextCallbackDiagnosticsAt) {
            diagnostics.callback(callbacks.diagnosticsSnapshot());
            nextCallbackDiagnosticsAt = saturatedAdd(now, 1_000L);
        }
        boolean mainFallback = mainSpool != null && state.fallbackAllowed(CollectorHelperProtocol.STREAM_MAIN, now);
        boolean secondaryFallback = secondarySpool != null &&
            state.fallbackAllowed(CollectorHelperProtocol.STREAM_SECONDARY, now);
        maintainWakeLock(mainFallback || secondaryFallback || state.fallbackAllowed(CollectorHelperProtocol.STREAM_BUSINESS, now));
        if (mainFallback && now >= mainNextAt) submitFallback(CollectorHelperProtocol.STREAM_MAIN, now);
        if (secondaryFallback && now >= secondaryNextAt) submitFallback(CollectorHelperProtocol.STREAM_SECONDARY, now);
        submitKpiSeeds();
        submitBusinessSeeds(now);
        ownerHandler.postDelayed(tick, TICK_MS);
    }

    private void submitBusinessSeeds(long now) {
        if (!state.callbackCaptureAllowed(CollectorHelperProtocol.STREAM_BUSINESS, now) || now < businessNextAt) return;
        synchronized (monitor) {
            if (closed || businessSeedInFlight) return;
            businessSeedInFlight = true;
        }
        try {
            orchestration.execute(() -> {
                try {
                    vendor.call(true, () -> callbacks.readBusinessSeeds(rows ->
                        runMeasuredRead(CollectorHelperProtocol.STREAM_BUSINESS, rows)));
                    businessNextAt = saturatedAdd(SystemClock.elapsedRealtime(), callbacks.businessSeedDelay());
                } catch (Throwable error) {
                    businessNextAt = saturatedAdd(SystemClock.elapsedRealtime(), 1_000L);
                    noteError(com.bydcollector.collector.util.OperationalEventDispatcherKt.diagnosticDetail(error, "Business initial/recovery GET"));
                } finally {
                    synchronized (monitor) { businessSeedInFlight = false; monitor.notifyAll(); }
                }
            });
        } catch (RejectedExecutionException error) {
            synchronized (monitor) { businessSeedInFlight = false; }
            noteError(com.bydcollector.collector.util.OperationalEventDispatcherKt.diagnosticDetail(error, "Business seed scheduling"));
        }
    }

    private void submitKpiSeeds() {
        HelperCallbackController.KpiSeedRequest request = callbacks.takeDueKpiSeeds();
        if (request == null) return;
        try {
            orchestration.execute(() -> runKpiSeeds(request));
        } catch (RejectedExecutionException error) {
            callbacks.cancelKpiSeeds(request, 500L);
            noteError("KPI seed scheduling rejected: " + describe(error));
        }
    }

    private void runKpiSeeds(HelperCallbackController.KpiSeedRequest request) {
        long[] startedWallMs = {-1L};
        long[] startedElapsedMs = {-1L};
        try {
            CollectorHelperDaemon.BatchResult result = vendor.call(true, () -> {
                startedWallMs[0] = Math.max(0L, System.currentTimeMillis());
                startedElapsedMs[0] = Math.max(0L, SystemClock.elapsedRealtime());
                return CollectorHelperDaemon.BatchEngine.run(request.rows, scalarReader, nativeReader);
            });
            callbacks.completeKpiSeeds(request, result, startedWallMs[0], startedElapsedMs[0],
                Math.max(0L, System.currentTimeMillis()), Math.max(0L, SystemClock.elapsedRealtime()));
        } catch (Throwable error) {
            long completedWallMs = Math.max(0L, System.currentTimeMillis());
            long completedElapsedMs = Math.max(0L, SystemClock.elapsedRealtime());
            if (closed || error instanceof InterruptedException || Thread.currentThread().isInterrupted()) {
                callbacks.cancelKpiSeeds(request, 500L);
            } else {
                callbacks.failKpiSeeds(request, error, startedWallMs[0], startedElapsedMs[0],
                    completedWallMs, completedElapsedMs);
                noteError("KPI seed GET failed: " + describe(error));
            }
        }
    }

    private void submitFallback(int stream, long now) {
        synchronized (monitor) {
            if (closed || (stream == CollectorHelperProtocol.STREAM_MAIN ? mainInFlight : secondaryInFlight)) return;
            if (stream == CollectorHelperProtocol.STREAM_MAIN) mainInFlight = true;
            else secondaryInFlight = true;
        }
        long generation = state.workGeneration(stream, now);
        try {
            orchestration.execute(() -> runFallback(stream, generation));
        } catch (RejectedExecutionException error) {
            finish(stream, false);
            noteError("runtime queue full for stream " + stream);
        }
    }

    private void runFallback(int stream, long generation) {
        long started = SystemClock.elapsedRealtime();
        long capturedWallMs = System.currentTimeMillis();
        long suggestedDelayMs = POLL_INTERVAL_MS;
        long responseElapsedMs = -1L;
        try {
            if (!fallbackCurrent(stream, generation)) return;
            if (stream == CollectorHelperProtocol.STREAM_MAIN) {
                if (!mainSpool.canAppend()) {
                    diagnostics.capSkippedPollCycle();
                    noteError("main app-gap spool cap reached");
                    return;
                }
                CollectorHelperDaemon.BatchResult result = vendor.call(true, () -> {
                    if (!fallbackCurrent(stream, generation)) throw new Canceled("main fallback canceled");
                    return callbacks.readHybrid(CollectorHelperProtocol.STREAM_MAIN, mainRows, false,
                        new HelperCallbackController.Poller() {
                            @Override public CollectorHelperDaemon.BatchResult poll(
                                List<CollectorHelperDaemon.Address> selected
                            ) throws Throwable {
                                if (!fallbackCurrent(stream, generation)) throw new Canceled("main fallback canceled");
                                return runMeasuredRead(CollectorHelperProtocol.STREAM_MAIN, selected);
                            }
                            @Override public boolean canceled() { return !fallbackCurrent(stream, generation); }
                        });
                });
                if (!fallbackCurrent(stream, generation)) return;
                responseElapsedMs = SystemClock.elapsedRealtime();
                suggestedDelayMs = result.nextDueDelayMs;
                if (result.noWork) return;
                setPersisting(stream, true);
                long sequence = mainSequence++;
                runPersistence(() -> {
                    TelemetryWorkerSpool.AppendResult appended = mainSpool.append(CollectorHelperDaemon.workerSample(
                        new TelemetryWorkerSampleIdentity(bootId, helperGeneration, sequence),
                        mainCatalogVersion, capturedWallMs, started, mainRows, result));
                    if (appended != TelemetryWorkerSpool.AppendResult.SUCCESS) {
                        throw new IllegalStateException("main spool append rejected: " + appended);
                    }
                });
                setPersisting(stream, false);
            } else {
                startSecondaryGapIfNeeded(generation);
                CollectorHelperDaemon.BatchResult result = readSecondaryChunk(
                    () -> fallbackCurrent(stream, generation));
                if (!fallbackCurrent(stream, generation)) return;
                responseElapsedMs = SystemClock.elapsedRealtime();
                suggestedDelayMs = result.nextDueDelayMs;
                if (result.noWork) return;
                if (result.values.length == 0) {
                    throw new IllegalStateException("secondary read returned no observations: " +
                        "status=" + result.batchStatus + " error=" + String.valueOf(result.error));
                }
                setPersisting(stream, true);
                runPersistence(() -> secondarySpool.append(secondaryCycle(result, capturedWallMs, started)));
                setPersisting(stream, false);
            }
        } catch (Canceled ignored) {
            // A claim, renewal, stop, pause, or resume canceled queued fallback work.
        } catch (Throwable error) {
            noteError("fallback stream " + stream + " failed: " + describe(error));
        } finally {
            setPersisting(stream, false);
            long ended = SystemClock.elapsedRealtime();
            long postReadMs = responseElapsedMs < 0L ? 0L : Math.max(0L, ended - responseElapsedMs);
            long remainingMs = Math.max(1L, suggestedDelayMs - postReadMs);
            long nextAt = saturatedAdd(ended, remainingMs);
            if (stream == CollectorHelperProtocol.STREAM_MAIN) mainNextAt = nextAt;
            else secondaryNextAt = nextAt;
            finish(stream, false);
        }
    }

    private CollectorHelperDaemon.BatchResult readSecondaryChunk(CheckCurrent current) throws Throwable {
        if (!current.ok()) throw new Canceled("secondary read canceled");
        return vendor.call(false, () -> {
            if (!current.ok()) throw new Canceled("secondary read canceled");
            return callbacks.readDueSecondary(new HelperCallbackController.Poller() {
                @Override public CollectorHelperDaemon.BatchResult poll(
                    List<CollectorHelperDaemon.Address> selected
                ) throws Throwable {
                    if (!current.ok()) throw new Canceled("secondary read canceled");
                    return runMeasuredRead(CollectorHelperProtocol.STREAM_SECONDARY, selected);
                }
                @Override public boolean canceled() { return !current.ok(); }
            });
        });
    }

    private CollectorHelperDaemon.BatchResult runMeasuredRead(
        int stream, List<CollectorHelperDaemon.Address> selected
    ) {
        CollectorHelperDaemon.BatchResult result =
            CollectorHelperDaemon.BatchEngine.run(selected, scalarReader, nativeReader);
        if (result.nativeGroupCount > 0 || result.fallbackGroupCount > 0 || result.fallbackReadCount > 0) {
            diagnostics.pollDuration(stream, result.elapsedMs);
        }
        return result;
    }

    private SecondaryTelemetrySpool.Cycle secondaryCycle(
        CollectorHelperDaemon.BatchResult result, long capturedWallMs, long capturedElapsedMs
    ) {
        List<SecondaryTelemetrySpool.Value> values = new ArrayList<>(result.values.length);
        List<Integer> sampledOrdinals = new ArrayList<>(result.requestedIndices.length);
        for (int resultIndex = 0; resultIndex < result.values.length; resultIndex++) {
            int ordinal = result.requestedIndices[resultIndex];
            CollectorHelperDaemon.ReadValue value = result.values[resultIndex];
            sampledOrdinals.add(ordinal);
            values.add(new SecondaryTelemetrySpool.Value(
                ordinal, value.status, value.raw != null, value.raw, value.error, false, value.getLineage));
        }
        return new SecondaryTelemetrySpool.Cycle(
            new SecondaryTelemetrySpool.CycleIdentity(
                bootId, helperGeneration, secondaryGapId, secondarySequence++),
            secondaryCatalogVersion, capturedWallMs, capturedElapsedMs,
            result.elapsedMs, result.batchStatus, result.mode, result.nativeAvailable,
            result.nativeGroupCount, result.fallbackGroupCount, result.fallbackReadCount,
            result.groupFailureCount, result.error, values, sampledOrdinals);
    }

    private void startSecondaryGapIfNeeded(long generation) {
        if (secondaryGapGeneration != generation) {
            secondaryGapGeneration = generation;
            secondaryGapId = UUID.randomUUID().toString();
            secondarySequence = 0L;
        }
    }

    private boolean fallbackCurrent(int stream, long generation) {
        long now = SystemClock.elapsedRealtime();
        return generation == state.workGeneration(stream, now) && state.fallbackAllowed(stream, now);
    }

    private boolean awaitSettled(int stream, long token, long epoch) {
        synchronized (monitor) {
            for (;;) {
                long now = SystemClock.elapsedRealtime();
                int access = state.authorizeLive(token, stream, epoch, now);
                if (access == CollectorHelperProtocol.STATUS_LEASE_EXPIRED ||
                    access == CollectorHelperProtocol.STATUS_STALE_TOKEN) return false;
                boolean busy = stream == CollectorHelperProtocol.STREAM_BUSINESS ? businessSeedInFlight : stream == CollectorHelperProtocol.STREAM_MAIN
                    ? mainInFlight || mainPersisting : secondaryInFlight || secondaryPersisting;
                busy = busy || callbacks.busy(stream);
                if (!busy && !vendor.hasQueued(stream == CollectorHelperProtocol.STREAM_MAIN)) return true;
                try {
                    monitor.wait(100L);
                } catch (InterruptedException error) {
                    Thread.currentThread().interrupt();
                    return false;
                }
            }
        }
    }

    private void signalChanged() {
        synchronized (monitor) { monitor.notifyAll(); }
        ownerHandler.removeCallbacks(tick);
        ownerHandler.post(tick);
    }

    private void refreshCallbackPlan() {
        synchronized (callbackPlanLock) {
            HelperStreamRuntimeState.StreamView[] views = state.streamViews(SystemClock.elapsedRealtime());
            callbacks.updatePlan(views[0], views[1], views[2]);
        }
    }

    private void finish(int stream, boolean persistenceOnly) {
        synchronized (monitor) {
            if (stream == CollectorHelperProtocol.STREAM_MAIN) {
                if (persistenceOnly) mainPersisting = false; else mainInFlight = false;
            } else {
                if (persistenceOnly) secondaryPersisting = false; else secondaryInFlight = false;
            }
            monitor.notifyAll();
        }
    }

    private void setPersisting(int stream, boolean value) {
        synchronized (monitor) {
            if (stream == CollectorHelperProtocol.STREAM_MAIN) mainPersisting = value;
            else secondaryPersisting = value;
            monitor.notifyAll();
        }
    }

    private boolean hasMainBacklog() {
        if (mainSpool == null) return false;
        try { return mainSpool.hasPending(); }
        catch (Throwable error) {
            noteError("main callback backlog check failed: " + android.util.Log.getStackTraceString(error));
            return true;
        }
    }

    private boolean hasSecondaryBacklog() {
        if (secondarySpool == null) return false;
        try { return secondarySpool.oldest() != null; }
        catch (Throwable error) {
            noteError("secondary callback backlog check failed: " + android.util.Log.getStackTraceString(error));
            return true;
        }
    }

    private void maintainWakeLock(boolean autonomous) {
        if (autonomous && !wakeAutonomous) {
            wakeAutonomous = true;
            wakeLock.enterAutonomousMode();
        } else if (!autonomous && wakeAutonomous) {
            wakeAutonomous = false;
            wakeLock.exitAutonomousMode();
        } else if (autonomous) {
            wakeLock.maintain();
        }
    }

    private void noteError(String message) {
        try { diagnostics.error(message); } catch (Throwable ignored) { }
        synchronized (monitor) {
            long now = SystemClock.elapsedRealtime();
            if (message.equals(lastError) && now < nextErrorLogAt) {
                repeatedErrors++;
                return;
            }
            String suffix = repeatedErrors == 0L ? "" : " (" + repeatedErrors + " similar failures suppressed)";
            CollectorHelperDaemon.log("WARN: " + message + suffix);
            lastError = message;
            repeatedErrors = 0L;
            nextErrorLogAt = saturatedAdd(now, 30_000L);
        }
    }

    private void runPersistence(PersistenceCall call) throws Throwable {
        CountDownLatch done = new CountDownLatch(1);
        AtomicReference<Throwable> failure = new AtomicReference<>();
        try {
            persistence.execute(() -> {
                try { call.run(); } catch (Throwable error) { failure.set(error); }
                finally { done.countDown(); }
            });
        } catch (RejectedExecutionException error) {
            throw new IllegalStateException("persistence queue full", error);
        }
        done.await();
        if (failure.get() != null) throw failure.get();
    }

    private static long saturatedAdd(long value, long increment) {
        return value > Long.MAX_VALUE - increment ? Long.MAX_VALUE : value + increment;
    }

    private static CollectorHelperDaemon.BatchResult rejected(int count, int status, String error) {
        CollectorHelperDaemon.ReadValue[] values = new CollectorHelperDaemon.ReadValue[count];
        for (int i = 0; i < count; i++) values[i] = CollectorHelperDaemon.ReadValue.error(status, error);
        return new CollectorHelperDaemon.BatchResult(
            status, CollectorHelperProtocol.MODE_REJECTED, false, 0, 0, 0, 0, 0L, values, error);
    }

    private static String describe(Throwable error) {
        Throwable current = error;
        while (current.getCause() != null && current.getCause() != current) current = current.getCause();
        String text = current.getClass().getSimpleName() + ": " +
            (current.getMessage() == null ? "no message" : current.getMessage());
        return text.length() <= 512 ? text : text.substring(0, 512);
    }

    @Override public void close() {
        closeAndAwait(5_000L);
    }

    void beginShutdown() {
        ownerStopDrainAllowed = true;
        stopNewWork();
    }

    private void stopNewWork() {
        closed = true;
        if (scalarReader instanceof AutoserviceConnection) ((AutoserviceConnection) scalarReader).close();
        ownerHandler.removeCallbacks(tick);
        synchronized (monitor) { monitor.notifyAll(); }
    }

    boolean closeAndAwait(long timeoutMs) {
        long budget = TimeUnit.MILLISECONDS.toNanos(Math.max(0L, timeoutMs));
        long deadline = System.nanoTime() + budget;
        stopNewWork();
        maintainWakeLock(false);
        callbackWorkersStopped = callbacks.closeAndAwait(remainingMillis(deadline));
        if (!callbackWorkersStopped || !callbacks.registrationWorkerStopped()) return false;

        vendor.close();
        orchestration.shutdown();
        if (!awaitTermination(orchestration, deadline)) return false;
        persistence.shutdown();
        return awaitTermination(persistence, deadline);
    }

    boolean callbackWorkersStopped() { return callbackWorkersStopped; }

    private static long remainingMillis(long deadlineNanos) {
        return Math.max(0L, TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime()));
    }

    private static boolean awaitTermination(ExecutorService executor, long deadlineNanos) {
        if (executor.isTerminated()) return true;
        long remaining = deadlineNanos - System.nanoTime();
        if (remaining <= 0L) return false;
        try {
            return executor.awaitTermination(remaining, TimeUnit.NANOSECONDS);
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    private interface CheckCurrent { boolean ok(); }
    interface VendorCall<T> { T run() throws Throwable; }
    private interface PersistenceCall { void run() throws Throwable; }
    private static final class Canceled extends Exception { Canceled(String message) { super(message); } }

    /** Two-level owner-Looper queue: every pending Main call runs before the next secondary chunk. */
    static final class VendorReadScheduler implements AutoCloseable {
        private final Consumer<Runnable> ownerPoster;
        private final ArrayDeque<Task<?>> high = new ArrayDeque<>();
        private final ArrayDeque<Task<?>> low = new ArrayDeque<>();
        private boolean posted;
        private boolean closed;

        VendorReadScheduler(Handler handler) { this(handler::post); }

        VendorReadScheduler(Consumer<Runnable> ownerPoster) { this.ownerPoster = ownerPoster; }

        void runForTest(boolean mainPriority, Runnable runnable) throws Throwable {
            call(mainPriority, () -> { runnable.run(); return null; });
        }

        <T> T call(boolean mainPriority, VendorCall<T> call) throws Throwable {
            Task<T> task = new Task<>(call);
            synchronized (this) {
                if (closed) throw new IllegalStateException("vendor scheduler closed");
                (mainPriority ? high : low).addLast(task);
                if (!posted) {
                    posted = true;
                    ownerPoster.accept(this::drainOne);
                }
            }
            task.done.await();
            if (task.error != null) throw task.error;
            return task.result;
        }

        synchronized boolean hasQueued(boolean mainPriority) {
            return !(mainPriority ? high : low).isEmpty();
        }

        private void drainOne() {
            Task<?> task;
            synchronized (this) {
                task = !high.isEmpty() ? high.removeFirst() : low.pollFirst();
                if (task == null) { posted = false; return; }
            }
            task.run();
            synchronized (this) {
                if (high.isEmpty() && low.isEmpty()) posted = false;
                else ownerPoster.accept(this::drainOne);
            }
        }

        @Override public synchronized void close() {
            closed = true;
            List<Task<?>> pending = new ArrayList<>();
            pending.addAll(high);
            pending.addAll(low);
            high.clear();
            low.clear();
            for (Task<?> task : pending) task.cancel();
        }

        private static final class Task<T> {
            final VendorCall<T> call;
            final CountDownLatch done = new CountDownLatch(1);
            T result;
            Throwable error;
            Task(VendorCall<T> call) { this.call = call; }
            void run() {
                try { result = call.run(); } catch (Throwable failure) { error = failure; }
                finally { done.countDown(); }
            }
            void cancel() { error = new IllegalStateException("vendor scheduler closed"); done.countDown(); }
        }
    }
}
