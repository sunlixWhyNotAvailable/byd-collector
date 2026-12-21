package com.bydcollector.collector.runtime

import android.Manifest
import android.content.Intent
import android.content.Context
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
import com.bydcollector.collector.adb.AdbLocalClient
import com.bydcollector.collector.service.CollectorSettings
import com.bydcollector.collector.ui.DashboardStateProvider
import com.bydcollector.collector.ui.compose.*
import com.bydcollector.collector.util.diagnosticDetail
import com.bydcollector.collector.runtime.StartupAccessSequence.Step
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import java.io.File
import java.security.MessageDigest
import java.util.zip.ZipFile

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
            LaunchedEffect(model.revision, resumed, focused, model.backgroundVisible) { continueAccess() }
            val dark = darkTheme
            BydCollectorTheme(dark) {
                Box(Modifier.fillMaxSize().background(LocalBydPalette.current.background)) {
                    if (model.installing && model.repairing) {
                        RuntimeRecoveryPanel(
                            language = language,
                            phase = RuntimeRecoveryUiPhase.INSTALLING,
                            darkTheme = dark,
                            onRetry = {},
                            onClose = ::finishAndRemoveTask
                        )
                    } else if (model.error != null) {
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
        if (!isChangingConfigurations && model.awaitingClient != null) model.clientLeftLauncher = true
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

    private fun continueAccess() {
        if (!resumed || !focused || isFinishing || model.error != null || model.flow.inFlight || model.confirming ||
            model.backgroundVisible || model.backgroundSettingsOpen) return
        val flow = model.flow
        val prefs = getSharedPreferences("startup_setup", MODE_PRIVATE)
        when (flow.step) {
            Step.BACKGROUND -> {
                if (flow.request == "startup" && automaticAccessCompleted && !model.temporaryHome) { launchClient(); return }
                if (flow.request == "startup" && (prefs.getInt("background_settings_version", -1) == BuildConfig.VERSION_CODE ||
                    prefs.getBoolean("background_settings_pending_return", false))) {
                    completeBackground()
                } else if (flow.begin(resumed, focused)) {
                    model.backgroundVisible = true
                    event("background_prompt", "request=${flow.request}")
                }
            }
            Step.ADB -> if (!adbPosted) {
                adbPosted = true
                handler.postDelayed(adbStart, 600L)
            }
            Step.INSTALL_SOURCE -> {
                // APP opens update installers itself; startup asks once, Update asks again while missing.
                if (packageManager.canRequestPackageInstalls() ||
                    (flow.request == "startup" && prefs.getBoolean("install_source_setup_consumed", false))) {
                    model.complete(Step.INSTALL_SOURCE)
                } else if (flow.begin(resumed, focused)) {
                    prefs.edit().putBoolean("install_source_setup_consumed", true).apply()
                    event("install_source_requested", "request=${flow.request}")
                    try { installSourceSettings.launch(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:$packageName"))) }
                    catch (error: RuntimeException) { event("install_source_failed", error.toString()); model.complete(Step.INSTALL_SOURCE) }
                }
            }
            Step.OVERLAY -> {
                // Android 10+ blocks the background installer without overlay; hints need it everywhere.
                val overlayNeeded = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q ||
                    (flow.request != "update" && CollectorSettings(this).isUpdateHintEnabled())
                // Installer access is a new purpose on Android 10+: ask once even if the hint prompt was consumed.
                val overlayKey = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) "overlay_installer_setup_consumed"
                    else "overlay_permission_setup_consumed"
                if (!overlayNeeded || Settings.canDrawOverlays(this) ||
                    (flow.request == "startup" && prefs.getBoolean(overlayKey, false))) {
                    model.complete(Step.OVERLAY)
                } else if (flow.begin(resumed, focused)) {
                    prefs.edit().putBoolean(overlayKey, true).apply()
                    event("overlay_requested", "request=${flow.request}")
                    try { overlaySettings.launch(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))) }
                    catch (error: RuntimeException) { event("overlay_failed", error.toString()); model.complete(Step.OVERLAY) }
                }
            }
            Step.LOCATION -> {
                val legacy = getSharedPreferences("runtime_launcher", MODE_PRIVATE)
                if (legacy.getBoolean("location_requested", false) || prefs.getBoolean("location_permission_setup_consumed", false) ||
                    checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
                    checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED) {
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
        model.backgroundSettingsOpen = false
        getSharedPreferences("startup_setup", MODE_PRIVATE).edit()
            .putInt("background_settings_version", BuildConfig.VERSION_CODE)
            .remove("background_settings_pending_return").apply()
        model.backgroundVisible = false
        event("background_handled", "version=${BuildConfig.VERSION_CODE}; OEM toggle not verified")
        if (model.flow.step == Step.BACKGROUND) model.complete(Step.BACKGROUND) else model.revision++
    }

    private fun openBackgroundSettings() {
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
            if (model.temporaryHome) model.awaitingClient = RuntimeControl.clientVisibleEpoch.value
            try {
                startActivity(RuntimeUiAppearance.forLaunch(Intent(intent.action).setClassName(RuntimeEndpoint.UI_PACKAGE,
                    "com.bydcollector.collector.MainActivity").apply {
                    intent.categories?.forEach(::addCategory)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                }, language, darkTheme))
                if (!model.temporaryHome) finishAndRemoveTask()
            } catch (error: RuntimeException) {
                clientLaunchFailed(error)
            }
            return
        }
        model.installing = true
        model.revision++
        val pending = model
        val app = applicationContext
        // The operation belongs to the owner, not the client being installed/replaced.
        Thread({
            val result = runCatching { synchronized(INSTALL_LOCK) {
                ensureClient(app) {
                    Handler(Looper.getMainLooper()).post { pending.repairing = true }
                }
            } }
            Handler(Looper.getMainLooper()).post {
                pending.installing = false
                pending.clientReady = result.isSuccess
                result.exceptionOrNull()?.let {
                    event("client_install_failed", it.diagnosticDetail())
                    if (pending.temporaryHome && it is ClientAuthorizationRequired) pending.authorizationLost()
                    else pending.error = it.toString()
                }
                pending.revision++
            }
        }, "collector-client-bootstrap").start()
    }

    companion object {
        private val INSTALL_LOCK = Any()
        private var verifiedClient: Pair<String, Long>? = null
        private var automaticAccessCompleted = false

    private fun ensureClient(context: Context, onRepairRequired: () -> Unit) = with(context) {
        fun installedIdentity(): Pair<String, Long>? = runCatching {
            val pm = packageManager
            val info = pm.getPackageInfo(RuntimeEndpoint.UI_PACKAGE, 0)
            val client = pm.getApplicationInfo(RuntimeEndpoint.UI_PACKAGE, 0)
            check(client.uid != applicationInfo.uid &&
                pm.checkSignatures(packageName, RuntimeEndpoint.UI_PACKAGE) == PackageManager.SIGNATURE_MATCH)
            client.sourceDir to info.lastUpdateTime
        }.getOrNull()
        // Installed APK paths are immutable; a replacement invalidates this process-local proof.
        val installed = installedIdentity()
        if (installed != null && installed == verifiedClient) return
        val expected = assets.open("collector-ui.apk").use(::sha256)
        fun matches(): Boolean = runCatching {
            val identity = installedIdentity() ?: return@runCatching false
            (File(identity.first).inputStream().use(::sha256) == expected).also { matches ->
                if (matches) verifiedClient = identity
            }
        }.getOrDefault(false)
        if (matches()) return
        onRepairRequired()
        val client = AdbLocalClient(File(filesDir, "adb_keys"))
        val authorization = client.checkAuthorizationReadOnly()
        if (authorization.category.startsWith("adb_key_")) {
            (applicationContext as BydCollectorApplication).recordUpdateEvent(
                "client_install_adb_key_failed", authorization.detail
            )
        }
        if (authorization.category == "adb_authorization_required") {
            throw ClientAuthorizationRequired("${authorization.message}: ${authorization.detail.orEmpty()}")
        }
        check(authorization.category == "adb_authorization_connected") {
            "${authorization.category}: ${authorization.message} ${authorization.detail.orEmpty()}"
        }
        val apk = applicationInfo.sourceDir
        val quote = { value: String -> "'" + value.replace("'", "'\\''") + "'" }
        val result = client.execShell("CLASSPATH=${quote(apk)} app_process / ${RuntimeUiInstallerMain::class.java.name} ${quote(apk)} $expected",
            timeoutMs = 120_000)
        check(result.ok && result.output.contains("COLLECTOR_UI_INSTALLED")) {
            "UI installation failed: ${result.error ?: result.output.take(300)}"
        }
        check(matches()) { "Installed UI identity or digest mismatch" }
    }

    }
}

private class ClientAuthorizationRequired(message: String) : IllegalStateException(message)

/** Retained across Activity recreation, including outstanding RSA and Android permission results. */
class RuntimeAccessModel : ViewModel() {
    internal lateinit var flow: StartupAccessSequence
    internal var initialized = false
    internal var revision by mutableIntStateOf(0)
    internal var backgroundVisible by mutableStateOf(false)
    internal var backgroundSettingsOpen = false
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

/** Shell UID extracts only our embedded, digest-checked APK; no private app data is exposed. */
object RuntimeUiInstallerMain {
    @JvmStatic fun main(args: Array<String>) {
        try {
            require(args.size == 2 && args[1].matches(Regex("[a-f0-9]{64}")))
            val target = File("/data/local/tmp/bydcollector-ui-${args[1]}.apk")
            try {
                ZipFile(args[0]).use { zip ->
                    val entry = requireNotNull(zip.getEntry("assets/collector-ui.apk"))
                    require(entry.size in 1..200_000_000)
                    zip.getInputStream(entry).use { input -> target.outputStream().use { input.copyTo(it) } }
                }
                check(target.inputStream().use(::sha256) == args[1]) { "Embedded UI digest mismatch" }
                val process = ProcessBuilder("/system/bin/pm", "install", "-r", target.absolutePath).redirectErrorStream(true).start()
                val output = process.inputStream.bufferedReader().use { it.readText() }
                check(process.waitFor() == 0 && output.trim() == "Success") { output.take(300) }
                println("COLLECTOR_UI_INSTALLED")
            } finally { target.delete() }
            kotlin.system.exitProcess(0)
        } catch (error: Exception) {
            System.err.println("UI_INSTALL_ERROR: ${error.javaClass.simpleName}: ${error.message}")
            kotlin.system.exitProcess(1)
        }
    }
}

private fun sha256(input: java.io.InputStream): String {
    val digest = MessageDigest.getInstance("SHA-256")
    val buffer = ByteArray(64 * 1024)
    while (true) { val count = input.read(buffer); if (count < 0) break; digest.update(buffer, 0, count) }
    return digest.digest().joinToString("") { "%02x".format(it) }
}
