package com.bydcollector.collector.runtime

import android.Manifest
import android.app.ActivityOptions
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import com.bydcollector.collector.BuildConfig
import com.bydcollector.collector.BydCollectorApplication
import com.bydcollector.collector.adb.AdbAuthorizationManager
import com.bydcollector.collector.adb.AdbReminder
import com.bydcollector.collector.service.CollectorSettings
import com.bydcollector.collector.ui.DashboardStateProvider
import com.bydcollector.collector.ui.compose.*
import com.bydcollector.collector.util.diagnosticDetail
import com.bydcollector.collector.runtime.StartupAccessSequence.Step
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/** Retains the public package, data and launcher identity, but never owns the Recents task. */
class RuntimeLauncherActivity : ComponentActivity(), HomeAccessActions {
    private lateinit var model: RuntimeAccessModel
    private var language by mutableStateOf(UiLanguage.UK)
    private var darkTheme by mutableStateOf(true)
    private val handler = Handler(Looper.getMainLooper())
    private var resumed by mutableStateOf(false)
    private var userLeaving = false
    private var focused by mutableStateOf(false)
    private var adbPosted = false
    private val adbStart = Runnable {
        adbPosted = false
        val flow = model.flow
        if (model.backgroundVisible || model.backgroundSettingsOpen || flow.step != Step.ADB ||
            !flow.begin(resumed, focused)) return@Runnable
        model.revision++
        val pending = model
        val app = applicationContext
        event("adb_started", "manual=${pending.manualAdb}")
        AdbAuthorizationManager.requestStartupAccess(app, pending.manualAdb) { authorized ->
            Handler(Looper.getMainLooper()).post { pending.completeAdb(flow, authorized) }
        }
    }
    private val backgroundSettings = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        completeBackground()
    }
    private val overlaySettings = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        event("overlay_returned", "granted=${Settings.canDrawOverlays(this)}")
        (application as BydCollectorApplication).updateRuntime.onPresentationAccessChanged()
        model.complete(Step.OVERLAY)
    }
    private val installSourceSettings = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        event("install_source_returned", "granted=${packageManager.canRequestPackageInstalls()}")
        model.complete(Step.INSTALL_SOURCE)
    }
    private val locationPermission = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { grants ->
        event("location_result", "granted=${grants.values.any { it }}")
        model.complete(Step.LOCATION)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        setTheme(if (RuntimeUiAppearance.dark(this)) com.bydcollector.collector.R.style.AppTheme
            else com.bydcollector.collector.R.style.AppTheme_Light)
        super.onCreate(savedInstanceState)
        check(!BuildConfig.RUNTIME_CLIENT)
        model = ViewModelProvider(this)[RuntimeAccessModel::class.java]
        if (!model.initialized) resetAccess(intent)
        language = launcherLanguage()
        darkTheme = RuntimeUiAppearance.dark(this)
        // The launcher is normally stopped by the time the initialized UI reports visibility.
        lifecycleScope.launch {
            RuntimeControl.clientVisibleEpoch.first { model.clientConfirmed(it) }
            finishAndRemoveTask()
        }
        setContent {
            var showSupport by rememberSaveable { mutableStateOf(false) }
            val reminder by AdbReminder.pending.collectAsStateWithLifecycle()
            LaunchedEffect(model.revision, resumed, focused, model.backgroundVisible, model.repairing, showSupport) {
                if (!showSupport) continueAccess()
            }
            val dark = darkTheme
            BydCollectorTheme(dark) {
                Box(Modifier.fillMaxSize().background(LocalBydPalette.current.background)) {
                    val updating = (model.upgradeSetup || model.repairing) && (model.installing || model.canHandOffUpgrade)
                    if (updating) {
                        RuntimeUpgradePanel(language, dark, model.backgroundVisible)
                    } else if (showClientError) {
                        RuntimeRecoveryPanel(
                            language = language,
                            phase = RuntimeRecoveryUiPhase.FAILED,
                            darkTheme = dark,
                            onRetry = ::retryClientInstall,
                            onClose = ::finishAndRemoveTask
                        )
                    } else if (model.temporaryHome) {
                        val app = applicationContext
                        val cache = remember { BydCollectorApplication.dashboardUiStateStore(app) }
                        LaunchedEffect(cache) {
                            if (cache.currentChrome() == null) {
                                try {
                                    cache.seed(DashboardStateProvider(app, { BydCollectorApplication.store(app) },
                                        CollectorSettings(app)).loadInitial())
                                } catch (error: Exception) {
                                    event("home_initial_failed", error.diagnosticDetail())
                                }
                            }
                        }
                        val snapshot by cache.chromeState.collectAsStateWithLifecycle()
                        StartupHome(snapshot?.state, language, dark, BuildConfig.VERSION_NAME, this@RuntimeLauncherActivity)
                    }
                    if (model.backgroundVisible && !showSupport) {
                        BackgroundAppsSetupPrompt(strings(language),
                            updating = updating,
                            onSupport = { showSupport = true },
                            onOpenSettings = ::openBackgroundSettings, onDismiss = ::completeBackground)
                    }
                    if (showSupport) {
                        SupportDialog(LocalBydPalette.current, language, onClose = { showSupport = false })
                    }
                    reminder?.takeIf { resumed && focused && !showSupport && model.canShowReminder }?.let { id ->
                        AdbReminderDialog(language, dark) { confirmAdb(id) }
                    }
                }
                BackHandler(enabled = (model.backgroundVisible || (!model.temporaryHome && model.flow.inFlight)) && !showSupport) {
                    if (model.backgroundVisible) completeBackground()
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        userLeaving = false
        if (model.clientLeftLauncher && !model.clientConfirmed(RuntimeControl.clientVisibleEpoch.value)) {
            clientLaunchFailed(IllegalStateException("Launcher resumed before Collector UI confirmed visibility"))
        }
        resumed = true
    }
    override fun onPause() { resumed = false; super.onPause() }
    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        userLeaving = true
    }
    override fun onStop() {
        if (!isChangingConfigurations && model.awaitingClient != null) {
            // A cold UI can open settings before reporting dashboard visibility.
            if (model.upgradeSetup) finishAndRemoveTask() else model.clientLeftLauncher = true
        }
        if (!isChangingConfigurations && (model.canShowReminder || model.confirming)) {
            AdbReminder.leftApplication(userLeaving || isFinishing)
        }
        super.onStop()
    }
    override fun onWindowFocusChanged(hasFocus: Boolean) { super.onWindowFocusChanged(hasFocus); focused = hasFocus }
    override fun onDestroy() {
        if (!isChangingConfigurations) RuntimeControl.accessHandoff = false
        handler.removeCallbacks(adbStart)
        super.onDestroy()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        // singleTask coalesces repeated launcher/manual requests while any access screen is active.
        if (model.flow.step != Step.COMPLETE || model.installing || model.confirming || model.awaitingClient != null ||
            model.backgroundVisible || model.backgroundSettingsOpen || model.error != null) return
        setIntent(intent)
        resetAccess(intent)
    }

    private fun resetAccess(intent: Intent) {
        val request = request(intent)
        val missingClient = request == "startup" && try {
            packageManager.getApplicationInfo(RuntimeEndpoint.UI_PACKAGE, 0)
            false
        } catch (_: PackageManager.NameNotFoundException) {
            true
        }
        model.reset(request, missingClient)
        if (request == "startup" && upgradeAccessPending(this)) {
            // The replacement broadcast may still be queued, or its process may have died.
            model.upgradeSetup = backgroundDue(this)
            // Package verification can outlive the first composition even when no repair is needed.
            if (model.upgradeSetup) {
                model.backgroundVisible = true
                event("background_prompt", "request=$request")
            }
            prepareClient(beforeAccess = true)
        }
    }

    override fun onLanguageSelected(language: UiLanguage) {
        CollectorSettings(this).setUiLanguageCode(language.code)
        RuntimeUiAppearance.save(this, language = language)
        this.language = language
    }

    override fun onDarkThemeSelected(dark: Boolean) {
        RuntimeUiAppearance.save(this, dark = dark)
        darkTheme = dark
    }

    override fun onGrantAdb() {
        if (!model.canRequestAccess) return
        handler.removeCallbacks(adbStart)
        adbPosted = false
        model.retryAdb()
    }

    private fun confirmAdb(id: String) {
        if (!resumed || !focused || isFinishing || !model.beginReminder()) return
        val pending = model
        val attempt = pending.flow
        AdbAuthorizationManager.requestStartupAccess(applicationContext, manual = true, confirmation = id) { authorized ->
            Handler(Looper.getMainLooper()).post { pending.completeReminder(attempt, authorized) }
        }
    }

    override fun onOpenBackgroundApps() {
        if (model.canRequestAccess) model.backgroundVisible = true
    }

    private fun request(intent: Intent): String =
        if (intent.component?.className == RuntimeLauncherActivity::class.java.name)
            intent.getStringExtra("accessRequest")?.takeIf { it in setOf("adb", "overlay", "background", "update") } ?: "startup"
        else "startup" // Exported launcher alias cannot inject a manual access request.

    private fun launcherLanguage(): UiLanguage =
        UiLanguage.fromCode(CollectorSettings(this).uiLanguageCode())

    private fun retryClientInstall() {
        if (model.installing || model.confirming) return
        if (model.temporaryHome) {
            model.error = null
            model.revision++
        } else model.retryAdb()
    }

    private fun clientLaunchFailed(error: Exception) {
        model.awaitingClient = null
        model.clientLeftLauncher = false
        model.clientReady = false
        model.error = error.toString()
        event("client_launch_failed", error.diagnosticDetail())
    }

    // A fast preflight failure must not preempt the per-version reminder or bypass it on Retry.
    private val showClientError: Boolean
        get() = model.error != null && (model.flow.step != Step.BACKGROUND || automaticAccessCompleted)

    private fun continueAccess() {
        if (!resumed || !focused || userLeaving || isFinishing || showClientError || model.confirming ||
            model.backgroundSettingsOpen) return
        // The verified UI can host the unanswered reminder while APP still owns access setup.
        if (model.canHandOffUpgrade) {
            launchClient()
            return
        }
        if (model.flow.inFlight || model.backgroundVisible) return
        val flow = model.flow
        val prefs = getSharedPreferences("startup_setup", MODE_PRIVATE)
        when (flow.step) {
            Step.BACKGROUND -> {
                if (flow.request == "startup" && automaticAccessCompleted && !model.temporaryHome) { launchClient(); return }
                if (flow.request == "startup" && !backgroundDue(this)) {
                    completeBackground()
                } else if (flow.begin(resumed, focused)) {
                    model.backgroundVisible = true
                    event("background_prompt", "request=${flow.request}")
                }
            }
            Step.ADB -> if (!adbPosted && !model.installing) {
                adbPosted = true
                handler.postDelayed(adbStart, 600L)
            }
            Step.INSTALL_SOURCE -> {
                // APP opens update installers itself; startup asks once, Update asks again while missing.
                if (!needsInstallSource(this, flow.request)) {
                    model.complete(Step.INSTALL_SOURCE)
                } else if (flow.begin(resumed, focused)) {
                    prefs.edit().putBoolean("install_source_setup_consumed", true).apply()
                    event("install_source_requested", "request=${flow.request}")
                    try { installSourceSettings.launch(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:$packageName"))) }
                    catch (error: RuntimeException) { event("install_source_failed", error.toString()); model.complete(Step.INSTALL_SOURCE) }
                }
            }
            Step.OVERLAY -> {
                if (!needsOverlay(this, flow.request)) {
                    model.complete(Step.OVERLAY)
                } else if (flow.begin(resumed, focused)) {
                    prefs.edit().putBoolean(overlayKey, true).apply()
                    event("overlay_requested", "request=${flow.request}")
                    try { overlaySettings.launch(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))) }
                    catch (error: RuntimeException) { event("overlay_failed", error.toString()); model.complete(Step.OVERLAY) }
                }
            }
            Step.LOCATION -> {
                if (!needsLocation(this)) {
                    model.complete(Step.LOCATION)
                } else if (flow.begin(resumed, focused)) {
                    prefs.edit().putBoolean("location_permission_setup_consumed", true).apply()
                    event("location_requested", "owner=$packageName")
                    try { locationPermission.launch(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)) }
                    catch (error: RuntimeException) { event("location_failed", error.toString()); model.complete(Step.LOCATION) }
                }
            }
            Step.COMPLETE -> {
                if (flow.request == "startup") {
                    if (!model.canLaunchClient) return
                    automaticAccessCompleted = true
                    launchClient()
                }
                else finishAndRemoveTask()
            }
        }
    }

    private fun completeBackground() {
        if (isFinishing) return
        model.backgroundSettingsOpen = false
        markBackgroundHandled(application as BydCollectorApplication)
        model.backgroundVisible = false
        if (model.flow.step == Step.BACKGROUND) model.complete(Step.BACKGROUND) else model.revision++
    }

    private fun openBackgroundSettings() {
        if (isFinishing || !model.backgroundVisible) return
        model.backgroundSettingsOpen = true
        model.backgroundVisible = false
        getSharedPreferences("startup_setup", MODE_PRIVATE).edit().putBoolean("background_settings_pending_return", true).apply()
        val intents = listOf(Intent(Intent.ACTION_MAIN).setClassName("com.byd.appstartmanagement",
            "com.byd.appstartmanagement.frame.AppStartManagement"),
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")), Intent(Settings.ACTION_SETTINGS))
        for (target in intents) {
            try { backgroundSettings.launch(target); event("background_settings_opened", target.toString()); return }
            catch (error: RuntimeException) { event("background_settings_failed", error.toString()) }
        }
        completeBackground()
    }

    private fun event(name: String, detail: String) {
        (application as BydCollectorApplication).recordUpdateEvent("startup_access_$name", detail)
    }

    private fun launchClient() {
        if (model.installing || model.awaitingClient != null) return
        if (model.clientReady) {
            val upgrading = model.canHandOffUpgrade
            if (model.temporaryHome || upgrading) model.awaitingClient = RuntimeControl.clientVisibleEpoch.value
            try {
                val client = RuntimeUiAppearance.forLaunch(Intent(intent.action).setClassName(RuntimeEndpoint.UI_PACKAGE,
                    "com.bydcollector.collector.MainActivity").apply {
                    intent.categories?.forEach(::addCategory)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                }, language, darkTheme)
                if (upgrading) {
                    // Keep the current window instead of a second Android splash on a cold UI process.
                    window.exitTransition = null
                    client.addFlags(Intent.FLAG_ACTIVITY_NO_ANIMATION)
                    client.putExtra(RuntimeUiAppearance.BACKGROUND_PROMPT, model.backgroundVisible)
                    startActivity(client, ActivityOptions.makeSceneTransitionAnimation(this).toBundle())
                } else startActivity(client)
                if (model.awaitingClient == null) finishAndRemoveTask()
            } catch (error: RuntimeException) {
                clientLaunchFailed(error)
            }
            return
        }
        prepareClient(beforeAccess = false)
    }

    private fun prepareClient(beforeAccess: Boolean) {
        model.installing = true
        model.revision++
        val pending = model
        val install = RuntimeUiInstaller.ensureClient(application as BydCollectorApplication)
        install.repairRequired.thenRun { handler.post { pending.repairing = true } }
        install.finished.whenComplete { _, error ->
            handler.post {
                pending.installing = false
                // Revalidate the cached package identity after a possibly long settings visit.
                pending.clientReady = error == null && (!beforeAccess || pending.upgradeSetup)
                if (error != null) pending.upgradeSetup = false
                when {
                    beforeAccess && error == null -> pending.temporaryHome = false
                    error == null -> Unit
                    // An installed but incompatible client is just as unusable as a missing one.
                    beforeAccess && error is ClientAdbUnavailable -> pending.temporaryHome = true
                    pending.temporaryHome && error is ClientAdbUnavailable && error.requiresGrant -> pending.authorizationLost()
                    else -> pending.error = error.toString()
                }
                pending.revision++
            }
        }
    }

    companion object {
        @Volatile private var automaticAccessCompleted = false

        internal fun backgroundDue(context: Context): Boolean {
            val prefs = context.getSharedPreferences("startup_setup", MODE_PRIVATE)
            return prefs.getInt("background_settings_version", -1) != BuildConfig.VERSION_CODE &&
                !prefs.getBoolean("background_settings_pending_return", false)
        }

        internal fun upgradeAccessPending(context: Context): Boolean {
            if (automaticAccessCompleted) return false
            val owner = context.packageManager.getPackageInfo(context.packageName, 0)
            return owner.lastUpdateTime != owner.firstInstallTime
        }

        private fun markBackgroundHandled(app: BydCollectorApplication) {
            app.getSharedPreferences("startup_setup", MODE_PRIVATE).edit()
                .putInt("background_settings_version", BuildConfig.VERSION_CODE)
                .remove("background_settings_pending_return").apply()
            app.recordUpdateEvent("startup_access_background_handled", "version=${BuildConfig.VERSION_CODE}; OEM toggle not verified")
        }

        internal fun answerBackground(app: BydCollectorApplication, opened: Boolean) {
            if (!upgradeAccessPending(app) || !backgroundDue(app)) return
            if (opened) app.getSharedPreferences("startup_setup", MODE_PRIVATE).edit()
                .putBoolean("background_settings_pending_return", true).apply()
            else markBackgroundHandled(app)
        }

        // The UI reports a focused return. Only APP can request Android permissions for its UID.
        internal fun continueUpgradeAccess(app: BydCollectorApplication) {
            if (!upgradeAccessPending(app) || backgroundDue(app) || CollectorSettings(app).isUserShutdownRequested()) return
            if (app.getSharedPreferences("startup_setup", MODE_PRIVATE).getBoolean("background_settings_pending_return", false)) {
                markBackgroundHandled(app)
            }
            if (needsOverlay(app, "startup") || needsInstallSource(app, "startup") || needsLocation(app)) {
                app.startActivity(Intent(app, RuntimeLauncherActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                RuntimeControl.accessHandoff = true
                return
            }
            AdbAuthorizationManager.requestStartupAccess(app, manual = false) {}
            automaticAccessCompleted = true
        }

        private val overlayKey get() = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q)
            "overlay_installer_setup_consumed" else "overlay_permission_setup_consumed"

        private fun needsOverlay(context: Context, request: String) = with(context) {
            (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q || (request != "update" && CollectorSettings(this).isUpdateHintEnabled())) &&
                !Settings.canDrawOverlays(this) &&
                (request != "startup" || !getSharedPreferences("startup_setup", MODE_PRIVATE).getBoolean(overlayKey, false))
        }

        private fun needsInstallSource(context: Context, request: String) = with(context) {
            !packageManager.canRequestPackageInstalls() &&
                (request != "startup" || !getSharedPreferences("startup_setup", MODE_PRIVATE).getBoolean("install_source_setup_consumed", false))
        }

        private fun needsLocation(context: Context) = with(context) {
            !getSharedPreferences("runtime_launcher", MODE_PRIVATE).getBoolean("location_requested", false) &&
                !getSharedPreferences("startup_setup", MODE_PRIVATE).getBoolean("location_permission_setup_consumed", false) &&
                checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED &&
                checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) != PackageManager.PERMISSION_GRANTED
        }
    }
}

/** Retained across Activity recreation, including outstanding RSA and Android permission results. */
class RuntimeAccessModel : ViewModel() {
    internal lateinit var flow: StartupAccessSequence
    internal var initialized = false
    internal var revision by mutableIntStateOf(0)
    internal var backgroundVisible by mutableStateOf(false)
    internal var backgroundSettingsOpen = false
    internal var upgradeSetup = false
    internal val canHandOffUpgrade get() = upgradeSetup && clientReady && !installing &&
        !temporaryHome && !backgroundSettingsOpen && error == null && flow.request == "startup" &&
        (flow.step == Step.BACKGROUND || (flow.step == Step.ADB && !flow.inFlight))
    internal var temporaryHome = false
    private var adbAuthorized = false
    internal val canLaunchClient get() = flow.step == Step.COMPLETE && (!temporaryHome || adbAuthorized)
    internal val canRequestAccess get() = temporaryHome && !installing && !confirming && !backgroundVisible && !backgroundSettingsOpen &&
        (flow.step == Step.ADB || (flow.step == Step.COMPLETE && !adbAuthorized))
    internal var error by mutableStateOf<String?>(null)
    internal var manualAdb = false
    internal var installing = false
    internal var repairing by mutableStateOf(false)
    internal var clientReady = false
    internal var awaitingClient: Long? = null
    internal var clientLeftLauncher = false
    internal var confirming = false
        private set
    internal val canShowReminder get() = flow.request == "startup" && !flow.inFlight && !backgroundVisible &&
        !backgroundSettingsOpen && !installing && !confirming && awaitingClient == null &&
        (error != null || (temporaryHome && flow.step == Step.COMPLETE && !adbAuthorized))

    internal fun beginReminder(): Boolean {
        if (!canShowReminder) return false
        confirming = true
        return true
    }

    internal fun completeReminder(attempt: StartupAccessSequence, authorized: Boolean) {
        if (attempt !== flow || !confirming) return
        confirming = false
        if (authorized) {
            adbAuthorized = true
            error = null
            repairing = false
        }
        revision++
    }

    internal fun clientConfirmed(epoch: Long): Boolean = awaitingClient?.let { epoch > it } == true

    internal fun authorizationLost() {
        adbAuthorized = false
        repairing = false
    }

    internal fun reset(request: String, missingClient: Boolean) {
        flow = StartupAccessSequence(request)
        temporaryHome = missingClient
        upgradeSetup = false
        adbAuthorized = false
        initialized = true
        manualAdb = request == "adb"
        confirming = false
        backgroundVisible = false
        error = null
        repairing = false
        clientReady = false
        revision++
    }

    internal fun retryAdb() {
        reset("startup", temporaryHome)
        flow.complete(Step.BACKGROUND)
        manualAdb = true
    }

    internal fun completeAdb(attempt: StartupAccessSequence, authorized: Boolean) {
        // FORCE cancels the previous local request and can deliver its terminal callback late.
        if (attempt !== flow || flow.step != Step.ADB || !flow.inFlight) return
        adbAuthorized = authorized
        complete(Step.ADB)
    }

    internal fun complete(step: Step) { flow.complete(step); revision++ }
}
