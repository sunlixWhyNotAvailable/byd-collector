package com.bydcollector.collector.ui.compose

import android.content.Context
import android.graphics.Color as AndroidColor
import android.graphics.Paint
import android.view.ViewGroup
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.key
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.graphics.graphicsLayer
import com.bydcollector.collector.telegram.TelegramTemplateLanguage
import com.bydcollector.collector.telegram.TelegramCommand
import com.bydcollector.collector.telegram.TelegramCommandConfig
import com.bydcollector.collector.telegram.TelegramCommands
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.viewinterop.AndroidView
import com.bydcollector.collector.R
import com.bydcollector.collector.ha.HaEndpointProfile
import com.bydcollector.collector.mqtt.HaMqttConfig
import com.bydcollector.collector.mqtt.MqttCleanupGroup
import com.bydcollector.collector.mqtt.MqttCleanupSelection
import com.bydcollector.collector.maintenance.ArchiveEntryStatus
import com.bydcollector.collector.maintenance.ArchiveStorageSnapshot
import com.bydcollector.collector.maintenance.ArchiveStorageItemState
import com.bydcollector.collector.maintenance.ArchiveStorageItemPhase
import com.bydcollector.collector.maintenance.ArchiveStorageJobMode
import com.bydcollector.collector.maintenance.ArchiveStorageJobStatus
import com.bydcollector.collector.maintenance.DbMaintenanceOperation
import com.bydcollector.collector.maintenance.DbMaintenanceUiState
import com.bydcollector.collector.service.CollectorService
import com.bydcollector.collector.service.TripCompressionService
import com.bydcollector.collector.service.TripCompressionState
import com.bydcollector.collector.telegram.TelegramEventType
import com.bydcollector.collector.telegram.TelegramNavigatorMask
import com.bydcollector.collector.telegram.ChargingEtaSelection
import com.bydcollector.collector.telegram.TelegramPayloadLimitState
import com.bydcollector.collector.telegram.TelegramTemplateCatalog
import com.bydcollector.collector.telegram.TelegramTemplateErrorKind
import com.bydcollector.collector.telegram.TelegramTemplateRenderer
import com.bydcollector.collector.ui.DashboardState
import com.bydcollector.collector.ui.ArchiveStorageRow
import com.bydcollector.collector.ui.projectArchiveStorageRows
import com.bydcollector.collector.ui.DebugRuntimeStatus
import com.bydcollector.collector.ui.RuntimeActionStatus
import com.bydcollector.collector.ui.VehicleKpis
import com.bydcollector.collector.data.normalized.AuxVoltageSource
import com.bydcollector.collector.ui.UiSessionState
import com.bydcollector.collector.update.ReleaseNotesSelector
import com.bydcollector.collector.update.ReleaseNotesHistory
import com.bydcollector.collector.update.ReleaseNotesEntry
import com.bydcollector.collector.update.UpdateInfo
import com.bydcollector.collector.update.UpdateHintAppearance
import com.bydcollector.collector.update.UpdateUiState
import com.bydcollector.collector.runtime.RuntimeDialogRecoveryShield
import java.util.Locale
import org.osmdroid.config.Configuration
import org.osmdroid.tileprovider.tilesource.XYTileSource
import org.osmdroid.util.BoundingBox
import org.osmdroid.util.GeoPoint
import org.osmdroid.views.MapView
import org.osmdroid.views.overlay.Marker
import org.osmdroid.views.overlay.Polyline
import kotlinx.coroutines.flow.collect

@Composable
fun BydCollectorApp(
    state: DashboardState?,
    chromeState: DashboardState? = state,
    activeTab: AppTab,
    navigationSession: UiSessionState,
    tabContentReady: Boolean,
    language: UiLanguage,
    darkTheme: Boolean,
    mqttDraft: MqttDraft,
    influxDraft: InfluxDraft,
    tripsUiState: TripsUiState = TripsUiState(),
    tripsUiActions: TripsUiActions = TripsUiActions(),
    telegramUiState: TelegramUiState = TelegramUiState(),
    telegramActions: TelegramUiActions = TelegramUiActions(),
    appVersionName: String = "",
    updateAutoCheckEnabled: Boolean = true,
    updateHintEnabled: Boolean = true,
    updateHintAppearance: UpdateHintAppearance = UpdateHintAppearance(),
    updateUiState: UpdateUiState = UpdateUiState.Hidden,
    adbReminder: String? = null,
    onConfirmAdb: (String) -> Unit = {},
    releaseNotesHistory: ReleaseNotesHistory? = null,
    onUpdateOfferPresented: () -> Unit = {},
    databaseMaintenanceUiState: DbMaintenanceUiState? = null,
    diagnosticsBusy: Boolean = false,
    actionUiState: BydCollectorActionUiState = BydCollectorActionUiState(),
    mqttCleanupUiState: MqttCleanupUiState = MqttCleanupUiState(),
    actions: BydCollectorActions,
    backgroundSetupPromptVisible: Boolean = false,
    onOpenBackgroundSettingsFromPrompt: () -> Unit = {},
    onDismissBackgroundSetupPrompt: () -> Unit = {}
) {
    val s = strings(language)
    val telegramFormState = rememberSaveableStateHolder()
    //renders the operational dashboard directly; this app intentionally has no landing/marketing screen
    BydCollectorTheme(darkTheme) {
        val p = LocalBydPalette.current
        var pendingArchiveDeleteIds by remember { mutableStateOf<List<String>>(emptyList()) }
        var showClearLogsDialog by remember { mutableStateOf(false) }
        var showUpdateHintSettings by remember { mutableStateOf(false) }
        var showSupportDialog by rememberSaveable { mutableStateOf(false) }
        var showMqttCleanup by remember { mutableStateOf(false) }
        var showTripsCompressionConfirm by remember { mutableStateOf(false) }
        val tripsCompression by TripCompressionService.state.collectAsStateWithLifecycle()
        LaunchedEffect(updateUiState, backgroundSetupPromptVisible) {
            if (!backgroundSetupPromptVisible && updateUiState != UpdateUiState.Hidden) {
                showUpdateHintSettings = false
                showSupportDialog = false
            }
        }
        SideEffect {
            if (!backgroundSetupPromptVisible && (updateUiState is UpdateUiState.Error || updateUiState is UpdateUiState.Cancelled ||
                updateUiState is UpdateUiState.CancelError)) actions.onUpdateDialogPresented()
        }
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(p.background)
        ) {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(horizontal = 18.dp, vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    TopHeader(
                        state = chromeState,
                        language = language,
                        darkTheme = darkTheme,
                        appVersionName = appVersionName,
                        strings = s,
                        actions = actions,
                        onSupportClick = { showSupportDialog = true }
                    )
                    DashboardSurface(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth()
                    ) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .weight(1f)
                        ) {
                            //mount only the active tab; navigation state lives in the process-owned session
                            when (activeTab) {
                                AppTab.MAIN -> MainTab(state, s, actions, actionUiState, navigationSession, tabContentReady)
                                AppTab.ALL_PARAMETERS -> AllParametersTab(state, s, language, actions, actionUiState, navigationSession, tabContentReady)
                                AppTab.TRIPS -> TripsTab(
                                    tripsUiState,
                                    tripsUiActions.copy(onCompressDatabase = { showTripsCompressionConfirm = true }),
                                    s,
                                    language,
                                    navigationSession,
                                    tripsUiState.databasePath.isNotBlank() || tripsUiState.years.isNotEmpty()
                                )
                                 AppTab.HA -> HaTab(
                                     state,
                                     s,
                                     mqttDraft,
                                     influxDraft,
                                     actions,
                                     actionUiState,
                                     navigationSession,
                                     tabContentReady,
                                     onOpenCleanup = {
                                         showMqttCleanup = true
                                         actions.onRefreshMqttCleanup()
                                     }
                                 )
                                AppTab.TELEGRAM -> telegramFormState.SaveableStateProvider("telegram") { TelegramTab(s, language, telegramUiState, telegramActions, actionUiState, navigationSession) }
                                 AppTab.STORAGE -> StorageTab(
                                    state = state,
                                    strings = s,
                                    actions = actions,
                                    actionUiState = actionUiState,
                                    onRequestDelete = { ids -> pendingArchiveDeleteIds = ids },
                                    session = navigationSession,
                                    contentReady = tabContentReady
                                )
                                AppTab.EXTRA -> ExtraTab(
                                    state = state,
                                    strings = s,
                                    updateAutoCheckEnabled = updateAutoCheckEnabled,
                                    updateHintEnabled = updateHintEnabled,
                                    diagnosticsBusy = diagnosticsBusy,
                                    actionUiState = actionUiState,
                                    actions = actions,
                                    language = language,
                                    darkTheme = darkTheme,
                                    onUpdateHintSettings = { showUpdateHintSettings = true },
                                    onRequestClearLogs = { showClearLogsDialog = true },
                                    session = navigationSession,
                                    contentReady = tabContentReady,
                                )
                            }
                        }
                    }
                    BottomTabs(activeTab = activeTab, strings = s, actions = actions)
                }
                if (backgroundSetupPromptVisible) {
                    if (showSupportDialog) SupportDialog(p, language, onClose = { showSupportDialog = false })
                    else BackgroundAppsSetupPrompt(
                        strings = s,
                        onSupport = { showSupportDialog = true },
                        onOpenSettings = onOpenBackgroundSettingsFromPrompt,
                        onDismiss = onDismissBackgroundSetupPrompt
                    )
                    return@Box
                }
                if (showMqttCleanup) {
                    MqttCleanupDialog(s, mqttCleanupUiState, actionUiState.mqttCleanup,
                        actions::onCleanupMqttIdentity, actions::onRefreshMqttCleanup,
                        onDismiss = { showMqttCleanup = false })
                }
                TailscaleAuthorization(actionUiState.tailscale, s, actions)
                if (databaseMaintenanceUiState != null) {
                    DatabaseMaintenanceDialog(
                        strings = s,
                        state = databaseMaintenanceUiState,
                        actionUiState = actionUiState,
                        onConfirm = actions::onConfirmDatabaseMaintenance,
                        onCancel = actions::onCancelDatabaseMaintenance,
                        onDismiss = actions::onDismissDatabaseMaintenance
                    )
                }
                if (pendingArchiveDeleteIds.isNotEmpty()) {
                    ArchiveDeleteDialog(
                        strings = s,
                        count = pendingArchiveDeleteIds.map { it.removeSuffix(".zip") }.distinct().size,
                        onConfirm = {
                            val ids = pendingArchiveDeleteIds
                            pendingArchiveDeleteIds = emptyList()
                            actions.onDeleteArchives(ids)
                        },
                        onDismiss = {
                            pendingArchiveDeleteIds = emptyList()
                        }
                    )
                }
                //Archive deletion reports inline in Storage; keep the rest of the UI interactive.
                if (showClearLogsDialog) {
                    ClearLogsDialog(
                        strings = s,
                        onConfirm = {
                            showClearLogsDialog = false
                            actions.onClearLogs()
                        },
                        onDismiss = { showClearLogsDialog = false },
                    )
                }
                if (showTripsCompressionConfirm || tripsCompression.running ||
                    tripsCompression.completed || tripsCompression.error != null) {
                    TripsCompressionDialog(
                        strings = s,
                        state = tripsCompression,
                        operationPending = actionUiState.isPending("tripCompression"),
                        dismissPending = actionUiState.isPending("tripCompressionDismiss"),
                        onConfirm = {
                            showTripsCompressionConfirm = false
                            tripsUiActions.onCompressDatabase()
                        },
                        onDismiss = {
                            showTripsCompressionConfirm = false
                            tripsUiActions.onDismissCompressionResult()
                        }
                    )
                }
                if (showUpdateHintSettings) {
                    UpdateHintSettingsDialog(
                        language = language,
                        darkTheme = darkTheme,
                        version = (updateUiState as? UpdateUiState.Available)?.info?.version ?: appVersionName,
                        appearance = updateHintAppearance,
                        onAppearanceChange = actions::onUpdateHintAppearanceChanged,
                        onClose = { showUpdateHintSettings = false }
                    )
                }
                if (showSupportDialog && updateUiState == UpdateUiState.Hidden) {
                    SupportDialog(p, language, onClose = { showSupportDialog = false })
                }
                if (updateUiState != UpdateUiState.Hidden) {
                    //The known update offer owns the top modal layer without cancelling unrelated work.
                    UpdateCheckDialog(
                        strings = s,
                        appVersionName = appVersionName,
                        language = language,
                        state = updateUiState,
                        actionUiState = actionUiState,
                        releaseNotesHistory = releaseNotesHistory,
                        onPresented = onUpdateOfferPresented,
                        onDismiss = actions::onDismissUpdateDialog,
                        onUpdate = actions::onInstallUpdate,
                        onCancel = actions::onCancelUpdateDownload
                    )
                }
                if (adbReminder != null && updateUiState == UpdateUiState.Hidden && !backgroundSetupPromptVisible &&
                    databaseMaintenanceUiState == null && pendingArchiveDeleteIds.isEmpty() &&
                    !showSupportDialog && !showUpdateHintSettings && !showClearLogsDialog && !showMqttCleanup &&
                    !showTripsCompressionConfirm && !tripsCompression.running && !tripsCompression.completed &&
                    tripsCompression.error == null) {
                    AdbReminderDialog(language, darkTheme) { onConfirmAdb(adbReminder) }
                }
            }
    }
}

@Composable
internal fun AdbReminderDialog(language: UiLanguage, dark: Boolean, onConfirm: () -> Unit) {
    val uk = language == UiLanguage.UK
    val p = LocalBydPalette.current
    BackHandler {}
    Box(
        Modifier.fillMaxSize().background(Color.Black.copy(alpha = if (dark) 0.48f else 0.32f)),
        contentAlignment = Alignment.Center
    ) {
        ModalInputBlocker()
        Column(
            Modifier.width(560.dp).clip(Rounded8).background(p.surface)
                .border(1.dp, p.borderStrong, Rounded8).padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Text(if (uk) "Необхідна повторна авторизація ADB" else "ADB authorization required again",
                color = p.text, fontWeight = FontWeight.Bold, fontSize = 22.sp)
            Text(buildAnnotatedString {
                append(if (uk) "Доступ ADB втрачено.\nУ наступному системному вікні встановіть прапорець "
                    else "ADB access was lost.\nIn the next system dialog, select ")
                withStyle(SpanStyle(fontWeight = FontWeight.Bold)) {
                    append(if (uk) "«Завжди\u00a0дозволяти»" else "“Always\u00a0allow”")
                }
                append(if (uk) " та підтвердьте авторизацію." else " and confirm authorization.")
            }, color = p.text, fontSize = 16.sp, lineHeight = 23.sp)
            ActionButton(if (uk) "ОК" else "OK", onConfirm, primary = true, modifier = Modifier.fillMaxWidth())
        }
    }
}

internal val BackgroundPromptWidth = 560.dp

@Composable
internal fun BackgroundAppsSetupPrompt(
    strings: UiStrings,
    updating: Boolean = false,
    onSupport: () -> Unit,
    onOpenSettings: () -> Unit,
    onDismiss: () -> Unit
) {
    val p = LocalBydPalette.current
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(p.background.copy(alpha = if (updating) 0.42f else 0.82f)),
        contentAlignment = Alignment.Center
    ) {
        //guard modal taps from reaching the dashboard behind the dialog
        ModalInputBlocker()
        Column(
            modifier = Modifier
                .width(BackgroundPromptWidth)
                .padding(vertical = 24.dp)
                .clip(Rounded8)
                .background(p.surface)
                .border(1.dp, p.borderStrong, Rounded8)
                .padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Text(
                text = strings.backgroundSetupTitle,
                color = p.text,
                fontSize = 20.sp,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Column(
                modifier = Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                Box(
                    Modifier.fillMaxWidth().clip(Rounded8)
                        .background(p.yellowSoft)
                        .border(1.dp, p.yellow.copy(alpha = 0.55f), Rounded8)
                        .padding(14.dp)
                ) {
                    Text(
                        text = strings.backgroundSetupMessage,
                        color = if (p.dark) p.yellow else p.text,
                        fontSize = 16.sp,
                        fontWeight = FontWeight.Bold,
                        lineHeight = 20.sp
                    )
                }
                Text(
                    text = strings.backgroundSetupBody,
                    color = p.muted,
                    fontSize = 14.sp,
                    lineHeight = 19.sp
                )
                Box(Modifier.fillMaxWidth().height(1.dp).background(p.border))
                Text(
                    text = strings.backgroundSupportTitle,
                    color = p.text,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.SemiBold,
                    lineHeight = 19.sp
                )
                Text(
                    text = strings.backgroundSupportBody,
                    color = p.muted,
                    fontSize = 14.sp,
                    lineHeight = 19.sp
                )
                Text(
                    text = strings.backgroundSupportAction,
                    color = p.accent,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.clip(RoundedCornerShape(4.dp))
                        .clickable(role = Role.Button, onClick = onSupport)
                        .padding(vertical = 12.dp)
                )
            }
            Row(
                modifier = Modifier
                    .fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.End),
                verticalAlignment = Alignment.CenterVertically
            ) {
                ActionButton(strings.backgroundSetupOpen, onOpenSettings, primary = true, modifier = Modifier.width(138.dp))
                ActionButton(strings.backgroundSetupDismiss, onDismiss, modifier = Modifier.width(138.dp))
            }
        }
    }
}

@Composable
internal fun StartupHome(
    state: DashboardState?,
    language: UiLanguage,
    darkTheme: Boolean,
    version: String,
    actions: HomeAccessActions
) {
    val s = strings(language)
    Column(Modifier.fillMaxSize().padding(horizontal = 18.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)) {
        TopHeader(state, language, darkTheme, version, s, actions, onSupportClick = null)
        DashboardSurface(Modifier.weight(1f).fillMaxWidth()) {
            Box(Modifier.fillMaxWidth().weight(1f)) {
                MainTab(state, s, actions, remember { BydCollectorActionUiState() }, remember { UiSessionState() }, true)
            }
        }
        BottomTabs(AppTab.MAIN, s, actions = null)
    }
}

@Composable
private fun TopHeader(
    state: DashboardState?,
    language: UiLanguage,
    darkTheme: Boolean,
    appVersionName: String,
    strings: UiStrings,
    actions: HomeAccessActions,
    onSupportClick: (() -> Unit)?
) {
    val p = LocalBydPalette.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(96.dp)
            .background(p.surface, Rounded8)
            .padding(horizontal = 18.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Image(
            painter = painterResource(R.drawable.collector_top_bar_icon),
            contentDescription = null,
            contentScale = ContentScale.Fit,
            modifier = Modifier.size(38.dp)
        )
        Spacer(Modifier.width(14.dp))
        Column(modifier = Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                Text(
                    text = "BYD Collector",
                    color = p.text,
                    fontSize = 24.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1
                )
                SupportHeaderAction(language, onSupportClick)
            }
            Text(
                //keep top bar copy tied to the actual build version
                text = "${strings.topBarSubtitle} | v$appVersionName",
                color = p.muted,
                fontSize = 13.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
        Column(
            verticalArrangement = Arrangement.spacedBy(6.dp),
            horizontalAlignment = Alignment.End
        ) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                val collectionStatus = collectionDisplayStatus(state, strings)
                StatusPill(
                    text = "${strings.collection}: ${collectionStatus.text}",
                    kind = collectionStatus.kind
                )
                StatusPill(
                    text = "${strings.adb}: ${if (state?.adbAuthorized == true) strings.ok else strings.missing}",
                    kind = if (state?.adbAuthorized == true) StatusKind.OK else StatusKind.ERROR
                )
                StatusPill(
                    text = "${strings.permissions}: ${if (state?.permissionsGranted == true) strings.ok else strings.missing}",
                    kind = if (state?.permissionsGranted == true) StatusKind.OK else StatusKind.ERROR
                )
                SegmentedControl(
                    left = strings.uk,
                    right = strings.en,
                    leftSelected = language == UiLanguage.UK,
                    onLeft = { actions.onLanguageSelected(UiLanguage.UK) },
                    onRight = { actions.onLanguageSelected(UiLanguage.EN) },
                    modifier = Modifier.width(138.dp),
                    animateSelection = true
                )
                SegmentedControl(
                    left = strings.dark,
                    right = strings.light,
                    leftSelected = darkTheme,
                    onLeft = { actions.onDarkThemeSelected(true) },
                    onRight = { actions.onDarkThemeSelected(false) },
                    modifier = Modifier.width(154.dp),
                    animateSelection = true
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                StatusPill(
                    text = "${strings.success}: ${state?.lastSuccessAt ?: "-"}",
                    kind = if (state?.lastSuccessAt != null) StatusKind.OK else StatusKind.WAITING
                )
                StatusPill(
                    text = "${strings.error}: ${state?.lastErrorAt ?: "-"}",
                    kind = if (state?.lastErrorAt != null) StatusKind.WARNING else StatusKind.WAITING
                )
            }
        }
    }
}

private val Rounded8 = androidx.compose.foundation.shape.RoundedCornerShape(8.dp)

private data class TelegramMessageDefinition(
    val type: TelegramMessageType,
    val variableKeys: List<String>
)

private val TelegramMessageDefinitions = listOf(
    TelegramMessageDefinition(
        TelegramMessageType.CHARGING_STARTED,
        listOf("soc", "battery_power_kw", "time")
    ),
    TelegramMessageDefinition(
        TelegramMessageType.CHARGING_PROGRESS,
        listOf(
            "soc",
            "charge_step_added_percent",
            "charge_step_added_kwh",
            "charge_step_duration",
            "charge_added_percent",
            "charge_added_kwh",
            "charge_duration",
            "battery_power_kw",
            "charge_type",
            "charge_time_to_full",
            "charge_full_time",
            "time"
        )
    ),
    TelegramMessageDefinition(
        TelegramMessageType.CHARGED_TO_100,
        listOf(
            "soc",
            "remaining_energy_kwh",
            "range_km",
            "time",
            "charge_added_percent",
            "charge_added_kwh",
            "charge_start_time",
            "charge_end_time",
            "charge_duration_hhmm"
        )
    ),
    TelegramMessageDefinition(
        TelegramMessageType.CHARGING_STOPPED,
        TelegramTemplateCatalog.spec(TelegramEventType.CHARGING_STOPPED).allowedVariables.toList()
    ),
    TelegramMessageDefinition(
        TelegramMessageType.CHARGE_GUN_CONNECTED,
        listOf("soc", "time")
    ),
    TelegramMessageDefinition(
        TelegramMessageType.CHARGE_GUN_DISCONNECTED,
        listOf("soc", "time")
    ),
    TelegramMessageDefinition(
        TelegramMessageType.LOW_12V_VOLTAGE,
        listOf("battery_12v", "time")
    ),
    TelegramMessageDefinition(
        TelegramMessageType.TELEMETRY_UNAVAILABLE,
        listOf("last_data_time", "error", "time")
    ),
    TelegramMessageDefinition(
        TelegramMessageType.TRIP_SUMMARY,
        listOf(
            "trip_distance_km",
            "trip_energy_kwh",
            "trip_avg_kwh_per_100km",
            "trip_discharged_kwh",
            "trip_driving_kwh",
            "trip_compressor_kwh",
            "trip_regenerated_kwh",
            "trip_net_kwh",
            "trip_net_kwh_per_100km",
            "trip_duration",
            "trip_start_time",
            "trip_end_time",
            "soc_start",
            "soc_end",
            "total_soc_start",
            "total_soc_end",
            "total_distance_km",
            "total_energy_kwh",
            "total_avg_kwh_per_100km",
            "total_discharged_kwh",
            "total_driving_kwh",
            "total_compressor_kwh",
            "total_regenerated_kwh",
            "total_net_kwh",
            "total_net_kwh_per_100km",
            "total_duration",
            "total_start_time",
            "total_end_time",
            "time"
        )
    )
)
private val TelegramMessageDefinitionRows = TelegramMessageDefinitions.chunked(2)

private data class TelegramNumberSetting(
    val label: String,
    val value: Float,
    val range: ClosedFloatingPointRange<Float>,
    val unit: String,
    val step: Float = 1f,
    val onValueChange: (Float) -> Unit
)

@Composable
private fun TabScrollColumn(
    tab: AppTab,
    session: UiSessionState,
    contentReady: Boolean,
    content: @Composable ColumnScope.() -> Unit
) {
    val sessionGeneration = session.captureGeneration()
    // A loading placeholder must not clamp away the retained ready-content offset.
    val scrollState = remember(tab, session, sessionGeneration, contentReady) {
        ScrollState(session.scrollOffset(tab))
    }
    LaunchedEffect(scrollState, contentReady) {
        if (!contentReady) return@LaunchedEffect
        snapshotFlow { scrollState.value }.collect { offset ->
            session.updateScrollOffset(tab, offset, sessionGeneration)
        }
    }
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(scrollState),
        verticalArrangement = Arrangement.spacedBy(10.dp),
        content = content
    )
}

@Composable
private fun MainTab(
    state: DashboardState?,
    strings: UiStrings,
    actions: HomeAccessActions,
    actionUiState: BydCollectorActionUiState,
    session: UiSessionState,
    contentReady: Boolean
) {
    val controls = actions as? BydCollectorActions
    TabScrollColumn(AppTab.MAIN, session, contentReady) {
        ScreenTitle(strings.mainTab, strings.mainSubtitle)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            MainCollectionCard(
                state = state,
                strings = strings,
                access = actions,
                actions = controls,
                actionUiState = actionUiState,
                modifier = Modifier.weight(1.15f)
            )
            MainStatusCard(
                state = state,
                strings = strings,
                actions = controls,
                actionUiState = actionUiState,
                modifier = Modifier.weight(1f)
            )
        }
        MainDatabaseCard(state, strings, modifier = Modifier.fillMaxWidth())
    }
}

@Composable
private fun MainCollectionCard(
    state: DashboardState?,
    strings: UiStrings,
    access: HomeAccessActions,
    actions: BydCollectorActions?,
    actionUiState: BydCollectorActionUiState,
    modifier: Modifier
) {
    SectionCard(title = strings.dataCollection, modifier = modifier.height(226.dp)) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            val status = state?.mainRuntimeStatus ?: RuntimeActionStatus.STOPPED
            ActionButton(
                if (status == RuntimeActionStatus.STARTING) strings.starting else strings.start,
                { actions?.onStartMain() },
                primary = true,
                enabled = actions != null && status != RuntimeActionStatus.STARTING && status != RuntimeActionStatus.RUNNING && !actionUiState.isPending("mainStart"),
                modifier = Modifier.weight(1f)
            )
            ActionButton(
                if (status == RuntimeActionStatus.STOPPING) strings.stopping else strings.stop,
                { actions?.onStopMain() },
                enabled = actions != null && status != RuntimeActionStatus.STOPPING && status != RuntimeActionStatus.STOPPED && !actionUiState.isPending("mainStop"),
                modifier = Modifier.weight(1f)
            )
        }
        Row(Modifier.fillMaxWidth().height(42.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(strings.permissions, color = LocalBydPalette.current.text, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(0.75f))
            ActionButton(
                if (actionUiState.adbGrant) strings.loading else strings.grantAdb,
                access::onGrantAdb,
                primary = true,
                enabled = !actionUiState.adbGrant,
                modifier = Modifier.weight(0.9f)
            )
            Spacer(Modifier.width(10.dp))
            ActionButton(strings.backgroundWork, access::onOpenBackgroundApps, modifier = Modifier.weight(0.9f))
        }
        SwitchControlRow(
            SwitchToggle(state?.autoStartEnabled == true, { actions?.onToggleMainAutoStart(it) },
                enabled = actions != null && !actionUiState.isPending("mainAuto")),
            Modifier.fillMaxWidth().height(42.dp)
        ) {
            Text(strings.autoStart, color = LocalBydPalette.current.text, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
        }
    }
}

@Composable
private fun MainStatusCard(
    state: DashboardState?,
    strings: UiStrings,
    actions: BydCollectorActions?,
    actionUiState: BydCollectorActionUiState,
    modifier: Modifier
) {
    val mainPollingStatus = mainRuntimeDisplay(state, strings)
    SectionCard(title = strings.status, modifier = modifier.height(226.dp)) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            StatusRow(strings.mainPolling, mainPollingStatus.text, mainPollingStatus.kind, modifier = Modifier.weight(1f))
            StatusRow(
                strings.allParameters,
                debugRuntimeDisplay(state, strings).first,
                debugRuntimeDisplay(state, strings).second,
                modifier = Modifier.weight(1f)
            )
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            val mqtt = ChannelStatusFormatter.display(state?.mqttRuntimeStatus, state?.mqttTransfer, strings)
            StatusRow("MQTT", mqtt.text, mqtt.kind, modifier = Modifier.weight(1f))
            val influx = ChannelStatusFormatter.display(state?.influxRuntimeStatus, state?.influxTransfer, strings)
            StatusRow("InfluxDB", influx.text, influx.kind, modifier = Modifier.weight(1f))
        }
        ActionButton(
            if (actionUiState.mainArchivePreflight) strings.loading else strings.archiveDatabase,
            { actions?.onOpenArchiveDatabase() },
            primary = true,
            enabled = actions != null && !actionUiState.mainArchivePreflight,
            modifier = Modifier.fillMaxWidth()
        )
    }
}

@Composable
private fun MainDatabaseCard(state: DashboardState?, strings: UiStrings, modifier: Modifier) {
    SectionCard(title = strings.database, modifier = modifier.height(142.dp)) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
            InfoRow(strings.size, UiSizeFormatter.bytes(state?.databaseSizeBytes ?: 0L, strings), modifier = Modifier.weight(0.84f), divider = true)
            ReadOnlyPathField(state?.databasePath ?: "-", modifier = Modifier.weight(1.06f))
        }
    }
}

@Composable
private fun AllParametersTab(
    state: DashboardState?,
    strings: UiStrings,
    language: UiLanguage,
    actions: BydCollectorActions,
    actionUiState: BydCollectorActionUiState,
    session: UiSessionState,
    contentReady: Boolean
) {
    DisposableEffect(actions) {
        onDispose { actions.onKpiViewportVisibilityChanged(false) }
    }
    TabScrollColumn(AppTab.ALL_PARAMETERS, session, contentReady) {
        ScreenTitle(strings.allTab, strings.allSubtitle)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            SectionCard(
                    title = strings.controls,
                    trailing = {
                        val debugStatus = debugRuntimeDisplay(state, strings)
                        StatusPill(
                            debugStatus.first,
                            debugStatus.second,
                            compact = true
                        )
                    },
                    modifier = Modifier
                        .weight(1f)
                        .height(344.dp)
                ) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        val debugStatus = state?.debugRuntimeStatus ?: DebugRuntimeStatus.STOPPED
                        val startAllowed = debugStatus != DebugRuntimeStatus.STARTING && debugStatus != DebugRuntimeStatus.RUNNING
                        ActionButton(
                            if (debugStatus == DebugRuntimeStatus.STARTING) strings.starting else strings.start,
                            actions::onStartDebug,
                            primary = true,
                            enabled = startAllowed && !actionUiState.isPending("debugStart"),
                            modifier = Modifier.weight(1f)
                        )
                        ActionButton(
                            if (debugStatus == DebugRuntimeStatus.STOPPING) strings.stopping else strings.stop,
                            actions::onStopDebug,
                            enabled = debugStatus != DebugRuntimeStatus.STOPPING && debugStatus != DebugRuntimeStatus.STOPPED && !actionUiState.isPending("debugStop"),
                            modifier = Modifier.weight(1f)
                        )
                    }
                    SwitchControlRow(
                        SwitchToggle(state?.debugAutoStartEnabled == true, actions::onToggleDebugAutoStart, enabled = !actionUiState.isPending("debugAuto")),
                        Modifier.fillMaxWidth().height(42.dp)
                    ) {
                        Text(strings.autoStart, color = LocalBydPalette.current.text, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                    }
                    Row(Modifier.fillMaxWidth().height(42.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text(strings.parametersPerCycle, color = LocalBydPalette.current.text, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                        NumericInput(state?.debugParameterCount?.toString().orEmpty(), modifier = Modifier.width(60.dp))
                    }
                    AuxVoltageControls(state?.vehicleKpis, strings, actionUiState, actions, Modifier.weight(1f))
                    Text(strings.auxSourceHint, color = LocalBydPalette.current.muted, fontSize = 12.sp, lineHeight = 16.sp)
                }
            VehicleKpiCard(state?.vehicleKpis, actionUiState.auxVoltageSource, strings, language, Modifier.weight(2f).height(344.dp)
                .onGloballyPositioned { coordinates ->
                    // boundsInWindow is clipped by the scroll viewport and window bounds.
                    actions.onKpiViewportVisibilityChanged(
                        coordinates.isAttached && !coordinates.boundsInWindow().isEmpty)
                })
        }
        DebugDatabaseCard(state, strings, actions, Modifier.fillMaxWidth())
    }
}

@Composable
private fun AuxVoltageControls(
    kpi: VehicleKpis?,
    strings: UiStrings,
    actionState: BydCollectorActionUiState,
    actions: BydCollectorActions,
    modifier: Modifier
) {
    val palette = LocalBydPalette.current
    val enabled = !actionState.isPending("auxVoltage")
    Column(modifier.fillMaxWidth().selectableGroup()) {
        AuxVoltageSource.entries.forEachIndexed { index, source ->
            if (index > 0) Box(Modifier.fillMaxWidth().height(1.dp).background(palette.border))
            val selected = actionState.auxVoltageSource == source
            val interaction = remember { MutableInteractionSource() }
            Row(
                modifier = Modifier.fillMaxWidth().weight(1f)
                    .switchRowPressFeedback(interaction, true)
                    .selectable(selected = selected, role = Role.RadioButton, enabled = enabled,
                        interactionSource = interaction, indication = null,
                        onClick = { if (!selected) actions.onSelectAuxVoltageSource(source) }),
                horizontalArrangement = Arrangement.spacedBy(14.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(if (source == AuxVoltageSource.BATTERY) strings.auxBatteryLabel else strings.auxSupplyLabel,
                    modifier = Modifier.weight(1f), color = palette.text, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                Text(kpi?.auxVoltage(source)?.precise ?: "-", color = palette.text,
                    fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                BydSwitch(selected, null, interactionSource = interaction)
            }
        }
    }
}

private fun debugRuntimeDisplay(state: DashboardState?, strings: UiStrings): Pair<String, StatusKind> {
    if (state?.dbMaintenanceStatus?.running == true &&
        state.dbMaintenanceStatus.operation == DbMaintenanceOperation.DEBUG_ARCHIVE) {
        return strings.stopping to StatusKind.WAITING
    }
    return when (state?.debugRuntimeStatus ?: DebugRuntimeStatus.STOPPED) {
        DebugRuntimeStatus.STOPPED -> strings.stopped to StatusKind.WAITING
        DebugRuntimeStatus.STARTING -> strings.starting to StatusKind.WAITING
        DebugRuntimeStatus.RUNNING -> MainPollStatusFormatter.queueStatus(state?.secondaryCallbackQueue, strings)
            ?.let { it.text to it.kind } ?: (strings.collectionRunning to StatusKind.OK)
        DebugRuntimeStatus.STOPPING -> strings.stopping to StatusKind.WAITING
        DebugRuntimeStatus.ERROR -> strings.error to StatusKind.ERROR
    }
}

private fun mainRuntimeDisplay(state: DashboardState?, strings: UiStrings): MainPollDisplayStatus {
    if (state?.dbMaintenanceStatus?.running == true &&
        state.dbMaintenanceStatus.operation == DbMaintenanceOperation.ARCHIVE) {
        return MainPollDisplayStatus(strings.stopping, StatusKind.WAITING)
    }
    return when (state?.mainRuntimeStatus ?: RuntimeActionStatus.STOPPED) {
        RuntimeActionStatus.STARTING -> MainPollDisplayStatus(strings.starting, StatusKind.WAITING)
        RuntimeActionStatus.STOPPING -> MainPollDisplayStatus(strings.stopping, StatusKind.WAITING)
        RuntimeActionStatus.ERROR -> MainPollDisplayStatus(strings.error, StatusKind.ERROR)
        else -> MainPollStatusFormatter.format(state?.mainPollingRunning == true,
            state?.lastPollStatus, strings, state?.mainCallbackQueue)
    }
}

private fun collectionDisplayStatus(state: DashboardState?, strings: UiStrings): MainPollDisplayStatus {
    val active = buildList {
        if (state != null && (state.mainRuntimeStatus != RuntimeActionStatus.STOPPED ||
                (state.dbMaintenanceStatus.running && state.dbMaintenanceStatus.operation == DbMaintenanceOperation.ARCHIVE))) {
            add(mainRuntimeDisplay(state, strings))
        }
        if (state != null && (state.debugRuntimeStatus != DebugRuntimeStatus.STOPPED ||
                (state.dbMaintenanceStatus.running && state.dbMaintenanceStatus.operation == DbMaintenanceOperation.DEBUG_ARCHIVE))) {
            val (text, kind) = debugRuntimeDisplay(state, strings)
            add(MainPollDisplayStatus(text, kind))
        }
    }
    return active.firstOrNull { it.kind == StatusKind.ERROR }
        ?: active.firstOrNull { it.kind == StatusKind.WARNING }
        ?: active.firstOrNull { it.kind == StatusKind.WAITING }
        ?: active.firstOrNull()
        ?: MainPollDisplayStatus(strings.idle, StatusKind.WAITING)
}

@Composable
private fun VehicleKpiCard(kpi: VehicleKpis?, auxSource: AuxVoltageSource, strings: UiStrings, language: UiLanguage, modifier: Modifier) {
    val chargeLabel = if (kpi?.batteryPowerCharging == true) strings.kpiCharging else strings.kpiDischarging
    SectionCard(title = strings.currentVehicleState, modifier = modifier, bodyPadding = 14.dp) {
        Spacer(Modifier.height(5.dp))
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val kpiWidth = (maxWidth - 30.dp) / 4 * 0.6f
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Column(Modifier.width(kpiWidth), verticalArrangement = Arrangement.spacedBy(18.dp)) {
                    KpiTile(strings.kpiSoc, kpi?.socPercent ?: "-", modifier = Modifier.fillMaxWidth())
                    KpiTile(strings.kpiSoh, kpi?.sohPercent ?: "-", modifier = Modifier.fillMaxWidth())
                    KpiTile(strings.kpiMinCell, kpi?.minCellVoltageV ?: "-", modifier = Modifier.fillMaxWidth())
                }
                Column(Modifier.width(kpiWidth), verticalArrangement = Arrangement.spacedBy(18.dp)) {
                    KpiTile(strings.kpiBatteryTemp, kpi?.batteryTempC ?: "-", modifier = Modifier.fillMaxWidth())
                    KpiTile(strings.kpiEnergyLeft, kpi?.remainingEnergyKwh ?: "-", modifier = Modifier.fillMaxWidth(),
                        unit = if (language == UiLanguage.UK) "кВт·год" else "kWh")
                    KpiTile(strings.kpiMaxCell, kpi?.maxCellVoltageV ?: "-", modifier = Modifier.fillMaxWidth())
                }
                Column(Modifier.width(kpiWidth), verticalArrangement = Arrangement.spacedBy(18.dp)) {
                    KpiTile(strings.kpiCabinTemp, kpi?.cabinTempC ?: "-", modifier = Modifier.fillMaxWidth())
                    KpiTile(chargeLabel, kpi?.batteryPowerKw ?: "-", modifier = Modifier.fillMaxWidth())
                    KpiTile(strings.kpiCellDelta, kpi?.cellVoltageDeltaMv ?: "-", modifier = Modifier.fillMaxWidth())
                }
                Column(Modifier.width(kpiWidth), verticalArrangement = Arrangement.spacedBy(18.dp)) {
                    KpiTile(strings.kpiPerfume1, kpi?.perfume1RemainingPercent ?: "-", modifier = Modifier.fillMaxWidth())
                    KpiTile(strings.kpiAirConditioning, kpi?.acCompressorPowerKw ?: "-", modifier = Modifier.fillMaxWidth())
                    KpiTile(strings.kpiBatteryVoltage, kpi?.batteryVoltageV ?: "-", modifier = Modifier.fillMaxWidth())
                }
                Column(Modifier.width(kpiWidth), verticalArrangement = Arrangement.spacedBy(18.dp)) {
                    KpiTile(strings.kpiPerfume2, kpi?.perfume2RemainingPercent ?: "-", modifier = Modifier.fillMaxWidth())
                    KpiTile(
                        strings.kpiAverageConsumption,
                        kpi?.averageConsumptionKwhPer100Km ?: "-",
                        modifier = Modifier.fillMaxWidth(),
                        unit = consumptionUnit(language)
                    )
                    KpiTile(strings.kpiBatteryCurrent, kpi?.batteryCurrentA ?: "-", modifier = Modifier.fillMaxWidth())
                }
                Column(Modifier.width(kpiWidth), verticalArrangement = Arrangement.spacedBy(18.dp)) {
                    KpiTile(strings.kpiPerfume3, kpi?.perfume3RemainingPercent ?: "-", modifier = Modifier.fillMaxWidth())
                    KpiTile(strings.kpiRange, kpi?.remainingRangeKm ?: "-", modifier = Modifier.fillMaxWidth())
                    KpiTile(strings.kpiAuxVoltage, kpi?.auxVoltage(auxSource)?.compact ?: "-", modifier = Modifier.fillMaxWidth())
                }
            }
        }
    }
}

@Composable
private fun DebugDatabaseCard(state: DashboardState?, strings: UiStrings, actions: BydCollectorActions, modifier: Modifier) {
    SectionCard(title = strings.database, modifier = modifier.height(226.dp)) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
            InfoRow(strings.size, UiSizeFormatter.bytes(state?.debugDatabaseSizeBytes ?: 0L, strings), modifier = Modifier.weight(0.84f), divider = true)
            ReadOnlyPathField(state?.debugDatabasePath ?: "-", modifier = Modifier.weight(1.06f))
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            InfoRow(strings.success, state?.debugLastReadingAt ?: "-", modifier = Modifier.weight(1f), divider = false)
            InfoRow(strings.error, state?.debugRuntimeError?.let { operationFailureDetail(strings, it) }
                ?: state?.debugLastErrorAt ?: state?.debugLastError?.let { operationFailureDetail(strings, it) } ?: "-",
                modifier = Modifier.weight(1f), divider = false)
        }
        Row(Modifier.fillMaxWidth()) {
            Spacer(Modifier.weight(1.15f))
            ActionButton(
                strings.archiveDatabase,
                actions::onOpenArchiveDebugDatabase,
                primary = true,
                modifier = Modifier.weight(1f)
            )
        }
    }
}

@Composable
private fun TripsTab(
    state: TripsUiState,
    actions: TripsUiActions,
    strings: UiStrings,
    language: UiLanguage,
    session: UiSessionState,
    contentReady: Boolean
) {
    var selectedTripId by remember { mutableStateOf<String?>(null) }
    val sessionGeneration = remember(session) { session.captureGeneration() }
    val yearIds = state.years.map { it.id }
    val monthIds = state.years.flatMap { it.months }.map { it.id }.toSet()
    val dayIds = state.years.flatMap { year -> year.months.flatMap { it.days } }.map { it.id }.toSet()
    LaunchedEffect(contentReady, yearIds, monthIds, dayIds) {
        if (!contentReady) return@LaunchedEffect
        if (!session.tripsExpansionInitialized && state.years.isNotEmpty()) {
            val year = state.years.first()
            val month = year.months.firstOrNull()
            val day = month?.days?.firstOrNull()
            session.initializeTripsExpansion(year.id, month?.id, day?.id, sessionGeneration)
        }
        session.reconcileTripsExpansion(yearIds.toSet(), monthIds, dayIds, sessionGeneration)
    }
    val selectedTrip = state.years.asSequence()
        .flatMap { it.months.asSequence() }
        .flatMap { it.days.asSequence() }
        .flatMap { it.trips.asSequence() }
        .firstOrNull { it.id == selectedTripId }
    TabScrollColumn(
        AppTab.TRIPS,
        session,
        contentReady && (state.years.isEmpty() || session.tripsExpansionInitialized)
    ) {
        ScreenTitle(strings.tripsTab, strings.tripsSubtitle)
        SectionCard(title = strings.database, modifier = Modifier.fillMaxWidth()) {
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.width(520.dp)) {
                    InfoRow(strings.size, UiSizeFormatter.bytes(state.databaseSizeBytes, strings), modifier = Modifier.fillMaxWidth())
                }
                Spacer(Modifier.weight(1f))
                Box(Modifier.width(860.dp)) {
                    ReadOnlyPathField(state.databasePath.ifBlank { "—" }, modifier = Modifier.fillMaxWidth())
                }
            }
            Spacer(Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Box(Modifier.width(520.dp)) {
                    ActionButton(
                        text = when {
                            !state.currentTripAvailabilityKnown -> strings.loading
                            state.availableCurrentTrip == null -> strings.noCurrentTrip
                            else -> strings.currentTrip
                        },
                        onClick = actions.onCurrentTripRequested,
                        enabled = state.currentTripAvailabilityKnown && state.availableCurrentTrip != null,
                        listAction = true,
                        fontSize = 13.sp,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
                Spacer(Modifier.weight(1f))
                Box(Modifier.width(860.dp)) {
                    ActionButton(strings.compressDatabase, actions.onCompressDatabase, primary = true, fontSize = 13.sp, modifier = Modifier.fillMaxWidth())
                }
            }
        }
        SectionCard(
            title = strings.routeColors,
            modifier = Modifier.fillMaxWidth(),
            bodyPadding = 0.dp,
            headerHeight = 50.dp,
            trailing = {
                Row(horizontalArrangement = Arrangement.spacedBy(16.dp), verticalAlignment = Alignment.CenterVertically) {
                    SegmentedControl(
                        left = strings.speed,
                        right = strings.consumption,
                        leftSelected = state.colorMetric == TripMapMetric.SPEED,
                        onLeft = { actions.onColorMetricChanged(TripMapMetric.SPEED) },
                        onRight = { actions.onColorMetricChanged(TripMapMetric.CONSUMPTION) },
                        leftWidth = 150.dp,
                        rightWidth = 210.dp,
                        fontSize = 13.sp,
                        animateSelection = true
                    )
                    TripThresholdRow(
                        strings = strings,
                        metric = state.colorMetric,
                        green = if (state.colorMetric == TripMapMetric.SPEED) state.speedGreenThreshold else state.consumptionGreenThreshold,
                        yellow = if (state.colorMetric == TripMapMetric.SPEED) state.speedYellowThreshold else state.consumptionYellowThreshold,
                        onChange = { green, yellow ->
                            if (state.colorMetric == TripMapMetric.SPEED) actions.onSpeedThresholdsChanged(green, yellow)
                            else actions.onConsumptionThresholdsChanged(green, yellow)
                        }
                    )
                }
            }
        ) {}
        SectionCard(strings.tripList, modifier = Modifier.fillMaxWidth(), bodyPadding = 0.dp) {
            if (state.years.isEmpty()) {
                Text(strings.noTrips, color = LocalBydPalette.current.muted, fontSize = 13.sp, modifier = Modifier.fillMaxWidth().padding(18.dp), textAlign = TextAlign.Center)
            } else {
                state.years.forEach { year ->
                    val yearExpanded = year.id in session.expandedTripYears
                    TripGroupRow(
                        strings, language, year.title, year.distanceKm, year.netKwh,
                        year.averageConsumptionKwhPer100Km, year.netCompleteness,
                        year.months.sumOf { it.days.sumOf { day -> day.trips.size } },
                        level = 0, expanded = yearExpanded,
                        onClick = { session.setTripYearExpanded(year.id, !yearExpanded, sessionGeneration) }
                    )
                    if (yearExpanded) year.months.forEach { month ->
                        val monthExpanded = month.id in session.expandedTripMonths
                        TripGroupRow(
                            strings, language, month.title, month.distanceKm, month.netKwh,
                            month.averageConsumptionKwhPer100Km, month.netCompleteness,
                            month.days.sumOf { it.trips.size },
                            level = 1, expanded = monthExpanded,
                            onClick = { session.setTripMonthExpanded(month.id, !monthExpanded, sessionGeneration) }
                        )
                        if (monthExpanded) month.days.forEach { day ->
                            val dayExpanded = day.id in session.expandedTripDays
                            TripGroupRow(
                                strings, language, day.title, day.distanceKm, day.netKwh,
                                day.averageConsumptionKwhPer100Km, day.netCompleteness, day.trips.size,
                                level = 2, expanded = dayExpanded,
                                onClick = { session.setTripDayExpanded(day.id, !dayExpanded, sessionGeneration) }
                            )
                            if (dayExpanded) {
                                TripTableHeader(strings)
                                day.trips.forEach { trip ->
                                    TripTableRow(
                                        strings,
                                        language,
                                        trip,
                                        loading = state.routeLoadingId == trip.id,
                                        onRoute = {
                                            selectedTripId = trip.id
                                            actions.onRouteRequested(trip.id)
                                        }
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
    selectedTrip?.let { trip ->
        TripRouteDialog(
            trip = trip,
            state = state,
            strings = strings,
            language = language,
            onDismiss = { selectedTripId = null }
        )
    }
    state.currentTripModal?.let { current ->
        TripRouteDialog(
            trip = current.trip,
            state = state,
            strings = strings,
            language = language,
            currentTrip = true,
            currentTripPosition = current.position,
            onDismiss = actions.onCurrentTripDismissed
        )
    }
}

@Composable
private fun TripThresholdRow(
    strings: UiStrings,
    metric: TripMapMetric,
    green: Int,
    yellow: Int,
    onChange: (Int, Int) -> Unit
) {
    var greenText by remember(metric, green) { mutableStateOf(green.toString()) }
    var yellowText by remember(metric, yellow) { mutableStateOf(yellow.toString()) }
    val speed = metric == TripMapMetric.SPEED
    val boundary = if (speed) ">=" else "<="
    val between = if (speed) ">" else "<"
    Row(horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically) {
        TripColorLabel(strings.green, LocalBydPalette.current.green, LocalBydPalette.current.greenSoft)
        TripRuleSymbol(boundary)
        TripThresholdField(greenText) { value ->
            greenText = value
            value.toIntOrNull()?.let { onChange(it, yellowText.toIntOrNull() ?: yellow) }
        }
        TripRuleSymbol(between)
        TripColorLabel(strings.yellow, LocalBydPalette.current.yellow, LocalBydPalette.current.yellowSoft)
        TripRuleSymbol(boundary)
        TripThresholdField(yellowText) { value ->
            yellowText = value
            value.toIntOrNull()?.let { onChange(greenText.toIntOrNull() ?: green, it) }
        }
        TripRuleSymbol(between)
        TripColorLabel(strings.red, LocalBydPalette.current.red, LocalBydPalette.current.redSoft)
    }
}

@Composable
private fun TripGroupRow(
    strings: UiStrings,
    language: UiLanguage,
    title: String,
    distanceKm: Double?,
    energyKwh: Double?,
    averageConsumption: Double?,
    energyCompleteness: TripEnergyCompleteness,
    tripCount: Int,
    level: Int,
    expanded: Boolean,
    onClick: () -> Unit
) {
    val p = LocalBydPalette.current
    val interactionSource = remember { MutableInteractionSource() }
    val pressed by interactionSource.collectIsPressedAsState()
    Column(Modifier.fillMaxWidth()) {
        Row(
            Modifier
                .fillMaxWidth()
                .height(48.dp)
                .background(if (pressed) p.activeSoft else if (level == 0) p.panelAlt else Color.Transparent)
                .clickable(interactionSource = interactionSource, indication = null, onClick = onClick)
                .padding(start = (12 + level * 18).dp, end = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                DisclosureMark(expanded)
                Spacer(Modifier.width(8.dp))
                Text(title, color = p.text, fontSize = if (level == 0) 17.sp else if (level == 1) 14.sp else 13.sp, fontWeight = if (level < 2) FontWeight.SemiBold else FontWeight.Medium)
            }
            Text(
                buildString {
                    append("${formatTripNumber(distanceKm, language)} ${distanceUnit(language)} • ${formatTripNumber(energyKwh, language)} ${energyUnit(language)} • ${formatTripNumber(averageConsumption, language)} ${consumptionUnit(language)} • ${tripCountLabel(tripCount, language)}")
                },
                color = p.muted,
                fontSize = 12.sp,
                textAlign = TextAlign.End
            )
        }
        Box(Modifier.fillMaxWidth().height(1.dp).background(p.border))
    }
}

@Composable
private fun TripTableHeader(strings: UiStrings, currentTripOpen: Boolean = false, includeRoute: Boolean = true) {
    val p = LocalBydPalette.current
    Row(
        Modifier
            .fillMaxWidth()
            .height(34.dp)
            .background(p.pathField.copy(alpha = 0.48f))
            .padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        val labels = buildList {
            add(if (currentTripOpen) strings.startNow else strings.startEnd)
            add(strings.duration)
            add(strings.distance)
            add("SOC")
            add(strings.used)
            add(strings.recovered)
            add(strings.batteryNet)
            add(strings.averageConsumption)
            if (includeRoute) add(strings.route)
        }
        labels.forEachIndexed { index, label ->
            if (index > 0) TripTableDivider()
            TripTableCell(label, p.muted, Modifier.weight(1f), fontSize = 12.sp)
        }
    }
    Box(Modifier.fillMaxWidth().height(1.dp).background(p.border))
}

@Composable
private fun TripTableRow(
    strings: UiStrings,
    language: UiLanguage,
    trip: TripSummaryUi,
    loading: Boolean,
    onRoute: (() -> Unit)?,
    currentTrip: Boolean = false
) {
    val p = LocalBydPalette.current
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 54.dp)
            .height(IntrinsicSize.Min)
            .padding(horizontal = 12.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        val endLabel = if (currentTrip && trip.open) strings.now else trip.endAt
        TripTableCell("${trip.startAt} → $endLabel", p.text, Modifier.weight(1f), FontWeight.SemiBold)
        TripTableDivider()
        TripTableCell(trip.duration, p.text, Modifier.weight(1f))
        TripTableDivider()
        TripTableCell("${formatTripNumber(trip.distanceKm, language)} ${distanceUnit(language)}", p.text, Modifier.weight(1f))
        TripTableDivider()
        TripTableCell("${formatSoc(trip.socStart, language)} → ${formatSoc(trip.socEnd, language)}", p.text, Modifier.weight(1f))
        TripTableDivider()
        TripTableCell(formatTripEnergy(trip.dischargedKwh, trip.energyCompleteness, language, strings), p.text, Modifier.weight(1f))
        TripTableDivider()
        TripTableCell(formatTripEnergy(trip.regeneratedKwh, trip.energyCompleteness, language, strings), p.text, Modifier.weight(1f))
        TripTableDivider()
        TripTableCell(formatTripEnergy(trip.netKwh, trip.netCompleteness, language, strings), p.text, Modifier.weight(1f))
        TripTableDivider()
        TripTableCell(formatTripConsumption(trip.averageConsumptionKwhPer100Km, trip.netCompleteness, language, strings), p.green, Modifier.weight(1f), FontWeight.SemiBold)
        onRoute?.let { openRoute ->
            TripTableDivider()
            Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
                ActionButton(
                    if (loading) strings.loading else strings.route,
                    openRoute,
                    enabled = !loading,
                    modifier = Modifier.width(108.dp),
                    listAction = true,
                    fontSize = 12.sp
                )
            }
        }
    }
    Box(Modifier.fillMaxWidth().height(1.dp).background(p.border.copy(alpha = 0.55f)))
}

@Composable
private fun TripTableDivider() {
    Box(Modifier.width(1.dp).fillMaxHeight().padding(vertical = 4.dp).background(LocalBydPalette.current.border))
}

@Composable
private fun RowScope.TripTableCell(
    text: String,
    color: Color,
    modifier: Modifier,
    weight: FontWeight = FontWeight.Normal,
    fontSize: TextUnit = 11.sp
) {
    Text(text, color = color, fontSize = fontSize, fontWeight = weight, textAlign = TextAlign.Center, maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = modifier.padding(horizontal = 2.dp))
}

@Composable
private fun DisclosureMark(expanded: Boolean) {
    val p = LocalBydPalette.current
    Canvas(Modifier.size(16.dp)) {
        val stroke = 2.dp.toPx()
        if (expanded) {
            drawLine(p.accent, Offset(size.width * 0.22f, size.height * 0.38f), Offset(size.width * 0.50f, size.height * 0.66f), stroke, StrokeCap.Round)
            drawLine(p.accent, Offset(size.width * 0.50f, size.height * 0.66f), Offset(size.width * 0.78f, size.height * 0.38f), stroke, StrokeCap.Round)
        } else {
            drawLine(p.accent, Offset(size.width * 0.38f, size.height * 0.22f), Offset(size.width * 0.66f, size.height * 0.50f), stroke, StrokeCap.Round)
            drawLine(p.accent, Offset(size.width * 0.66f, size.height * 0.50f), Offset(size.width * 0.38f, size.height * 0.78f), stroke, StrokeCap.Round)
        }
    }
}

private fun formatTripNumber(value: Double?, language: UiLanguage): String = value?.takeIf { it.isFinite() }?.let {
    "%.1f".format(Locale.US, it).trimEnd('0').trimEnd('.').let { text -> if (language == UiLanguage.UK) text.replace('.', ',') else text }
} ?: "—"

private fun formatSoc(value: Double?, language: UiLanguage): String = formatTripNumber(value, language).let { if (it == "—") it else "$it%" }

private fun formatTripEnergy(value: Double?, completeness: TripEnergyCompleteness, language: UiLanguage, strings: UiStrings): String =
    formatTripMetric(value, completeness, language, strings, energyUnit(language))

private fun formatTripConsumption(value: Double?, completeness: TripEnergyCompleteness, language: UiLanguage, strings: UiStrings): String =
    formatTripMetric(value, completeness, language, strings, consumptionUnit(language))

private fun formatTripMetric(
    value: Double?,
    completeness: TripEnergyCompleteness,
    language: UiLanguage,
    strings: UiStrings,
    unit: String
): String {
    val formatted = value?.takeIf(Double::isFinite)?.let {
        "%.1f".format(Locale.US, it).let { text -> if (language == UiLanguage.UK) text.replace('.', ',') else text }
    } ?: "—"
    if (formatted == "—") return formatted
    return "$formatted $unit"
}

private fun distanceUnit(language: UiLanguage) = if (language == UiLanguage.UK) "км" else "km"
private fun energyUnit(language: UiLanguage) = if (language == UiLanguage.UK) "кВт·год" else "kWh"
private fun consumptionUnit(language: UiLanguage) = if (language == UiLanguage.UK) "кВт·год/100 км" else "kWh/100 km"
private fun tripCountLabel(count: Int, language: UiLanguage): String = if (language == UiLanguage.EN) {
    "$count ${if (count == 1) "trip" else "trips"}"
} else {
    val word = when {
        count % 10 == 1 && count % 100 != 11 -> "поїздка"
        count % 10 in 2..4 && count % 100 !in 12..14 -> "поїздки"
        else -> "поїздок"
    }
    "$count $word"
}

@Composable
private fun TripColorLabel(text: String, color: Color, background: Color) {
    Box(Modifier.height(34.dp).width(78.dp).clip(Rounded8).background(background).border(1.dp, color.copy(alpha = 0.58f), Rounded8), contentAlignment = Alignment.Center) {
        Text(text, color = color, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
    }
}

@Composable
private fun TripRuleSymbol(symbol: String) {
    Text(symbol, color = LocalBydPalette.current.muted, fontSize = 14.sp, fontWeight = FontWeight.Bold, textAlign = TextAlign.Center, modifier = Modifier.width(28.dp))
}

@Composable
private fun TripThresholdField(value: String, onValueChange: (String) -> Unit) {
    val p = LocalBydPalette.current
    val keyboardCommit = rememberKeyboardCommit()
    BasicTextField(
        value = value,
        onValueChange = { onValueChange(it.filter(Char::isDigit).take(3)) },
        singleLine = true,
        keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(
            keyboardType = KeyboardType.Number,
            imeAction = ImeAction.Done
        ),
        keyboardActions = androidx.compose.foundation.text.KeyboardActions(onDone = { keyboardCommit.onDone() }),
        textStyle = TextStyle(color = p.text, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, textAlign = TextAlign.Center),
        modifier = keyboardCommit.modifier.width(62.dp).height(38.dp).clip(Rounded8).background(p.pathField).border(1.dp, p.borderStrong, Rounded8).padding(horizontal = 8.dp, vertical = 9.dp)
    )
}

@Composable
private fun TripRouteDialog(
    trip: TripSummaryUi,
    state: TripsUiState,
    strings: UiStrings,
    language: UiLanguage,
    currentTrip: Boolean = false,
    currentTripPosition: CurrentTripPositionUi? = null,
    onDismiss: () -> Unit
) {
    var metric by rememberSaveable(trip.id) { mutableStateOf(TripMapMetric.SPEED) }
    val p = LocalBydPalette.current
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(dismissOnClickOutside = false, usePlatformDefaultWidth = false)) {
        Box(Modifier.fillMaxSize().background(p.background.copy(alpha = 0.82f)), contentAlignment = Alignment.Center) {
            ModalInputBlocker()
            Column(Modifier.fillMaxWidth(0.92f).fillMaxHeight(0.86f).background(p.panel, Rounded8).border(1.dp, p.borderStrong, Rounded8).padding(14.dp)) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Column {
                        Text(if (currentTrip) strings.currentTrip else strings.tripRoute, color = p.text, fontSize = 19.sp, fontWeight = FontWeight.SemiBold)
                        Text(
                            if (currentTrip) {
                                when {
                                    !trip.open -> strings.currentTripCompleted
                                    trip.energyObservedAt != null -> String.format(strings.currentTripUpdatedAt, trip.energyObservedAt)
                                    else -> strings.currentTripActive
                                }
                            } else {
                                "${trip.startAt} → ${trip.endAt} • ${formatTripNumber(trip.distanceKm, language)} ${distanceUnit(language)}"
                            },
                            color = p.muted,
                            fontSize = 12.sp
                        )
                    }
                }
                Spacer(Modifier.height(12.dp))
                if (currentTrip) {
                    TripTableHeader(strings, currentTripOpen = trip.open, includeRoute = false)
                    TripTableRow(strings, language, trip, loading = false, onRoute = null, currentTrip = true)
                    Spacer(Modifier.height(12.dp))
                }
                val currentTripHasFinish = !trip.open && trip.route.any { !it.gap && it.final }
                TripMapView(
                    points = trip.route,
                    metric = metric,
                    speedGreen = state.speedGreenThreshold,
                    speedYellow = state.speedYellowThreshold,
                    consumptionGreen = state.consumptionGreenThreshold,
                    consumptionYellow = state.consumptionYellowThreshold,
                    viewportKey = trip.id,
                    preserveViewportOnUpdate = true,
                    showFinish = !currentTrip || currentTripHasFinish,
                    requireFinalFinish = currentTrip,
                    currentTripPosition = currentTripPosition.takeIf { currentTrip && trip.open },
                    modifier = Modifier.weight(1f).fillMaxWidth()
                )
                Row(Modifier.fillMaxWidth().padding(top = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                    SegmentedControl(
                        left = strings.colorBySpeed,
                        right = strings.colorByConsumption,
                        leftSelected = metric == TripMapMetric.SPEED,
                        onLeft = { metric = TripMapMetric.SPEED },
                        onRight = { metric = TripMapMetric.CONSUMPTION },
                        leftWidth = 170.dp,
                        rightWidth = 190.dp,
                        fontSize = 13.sp,
                        animateSelection = true
                    )
                    Spacer(Modifier.width(18.dp))
                    TripEndpointLegend(R.drawable.ic_trip_start_marker, strings.tripStart)
                    if (!currentTrip || currentTripHasFinish) {
                        Spacer(Modifier.width(12.dp))
                        TripEndpointLegend(R.drawable.ic_trip_finish_marker, strings.tripFinish)
                    }
                    currentTripPosition?.takeIf { currentTrip && trip.open }?.let { position ->
                        Spacer(Modifier.width(12.dp))
                        TripEndpointLegend(
                            R.drawable.ic_trip_finish_marker,
                            if (position.state == CurrentTripPositionState.CURRENT) {
                                strings.tripCurrentPosition
                            } else {
                                strings.tripLastKnownPosition
                            }
                        )
                    }
                    Spacer(Modifier.width(12.dp))
                    TripNoDataLegend(strings.tripNoData)
                    Spacer(Modifier.weight(1f))
                    ActionButton(strings.close, onDismiss, modifier = Modifier.width(140.dp))
                }
            }
            RuntimeDialogRecoveryShield("trip-route:${trip.id}")
        }
    }
}

private fun createTripMap(context: Context): MapView {
    val cache = java.io.File(context.cacheDir, "osmdroid").apply { mkdirs() }
    trimTripMapCache(cache)
    Configuration.getInstance().load(context, context.getSharedPreferences("osmdroid", Context.MODE_PRIVATE))
    Configuration.getInstance().userAgentValue = "BYD Collector/2.7.0"
    Configuration.getInstance().osmdroidTileCache = cache
    return MapView(context).apply {
        setTileSource(XYTileSource(
            "OpenStreetMap",
            0,
            19,
            256,
            ".png",
            arrayOf("https://tile.openstreetmap.org/")
        ))
        setMultiTouchControls(true)
        layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
    }
}

private fun trimTripMapCache(cache: java.io.File) {
    val files = cache.walkTopDown().filter { it.isFile }.toList()
    var bytes = files.sumOf { it.length() }
    if (bytes <= 64L * 1024L * 1024L) return
    files.sortedBy { it.lastModified() }.forEach { file ->
        if (bytes <= 64L * 1024L * 1024L) return@forEach
        bytes -= file.length()
        runCatching { file.delete() }
    }
}

@Composable
private fun TripMapView(
    points: List<TripRoutePointUi>,
    metric: TripMapMetric,
    speedGreen: Int,
    speedYellow: Int,
    consumptionGreen: Int,
    consumptionYellow: Int,
    viewportKey: String,
    preserveViewportOnUpdate: Boolean = false,
    showFinish: Boolean = true,
    requireFinalFinish: Boolean = false,
    currentTripPosition: CurrentTripPositionUi? = null,
    modifier: Modifier = Modifier
) {
    val p = LocalBydPalette.current
    val context = androidx.compose.ui.platform.LocalContext.current
    Box(modifier.clip(Rounded8).background(p.pathField).border(1.dp, p.border, Rounded8)) {
        if (points.none { !it.gap }) {
            Text("© OpenStreetMap contributors", color = p.muted, fontSize = 10.sp, modifier = Modifier.align(Alignment.BottomEnd).padding(8.dp))
        } else {
            AndroidView(
                modifier = Modifier.fillMaxSize(),
                factory = { createTripMap(context) },
                update = { map ->
                    updateTripMap(
                        map, points, metric, speedGreen, speedYellow, consumptionGreen, consumptionYellow,
                        viewportKey, preserveViewportOnUpdate, showFinish, requireFinalFinish, currentTripPosition
                    )
                },
                onRelease = MapView::onDetach
            )
            Text("© OpenStreetMap contributors", color = p.muted, fontSize = 10.sp, modifier = Modifier.align(Alignment.BottomEnd).background(p.surface.copy(alpha = 0.86f), Rounded8).padding(horizontal = 8.dp, vertical = 4.dp))
        }
    }
}

private fun updateTripMap(
    map: MapView,
    points: List<TripRoutePointUi>,
    metric: TripMapMetric,
    speedGreen: Int,
    speedYellow: Int,
    consumptionGreen: Int,
    consumptionYellow: Int,
    viewportKey: String,
    preserveViewportOnUpdate: Boolean,
    showFinish: Boolean,
    requireFinalFinish: Boolean,
    currentTripPosition: CurrentTripPositionUi?
) {
    val priorRender = map.tag as? TripMapRenderState
    val routeRenderUnchanged =
        priorRender?.points === points && priorRender.metric == metric &&
        priorRender.speedGreen == speedGreen && priorRender.speedYellow == speedYellow &&
        priorRender.consumptionGreen == consumptionGreen && priorRender.consumptionYellow == consumptionYellow &&
        priorRender.showFinish == showFinish && priorRender.requireFinalFinish == requireFinalFinish
    if (routeRenderUnchanged) {
        val stableRender = checkNotNull(priorRender)
        if (stableRender.currentTripPosition == currentTripPosition) return
        val marker = updateCurrentTripPositionMarker(
            map = map,
            points = points,
            position = currentTripPosition,
            existing = stableRender.currentTripPositionMarker
        )
        map.tag = stableRender.copy(
            currentTripPosition = currentTripPosition,
            currentTripPositionMarker = marker
        )
        map.invalidate()
        return
    }
    map.overlays.clear()
    val runs = buildList {
        var run = mutableListOf<TripRoutePointUi>()
        points.forEach { point ->
            if (point.gap || !point.latitude.isFinite() || !point.longitude.isFinite()) {
                if (run.isNotEmpty()) add(run)
                run = mutableListOf()
            } else {
                run += point
            }
        }
        if (run.isNotEmpty()) add(run)
    }
    val p = runs.flatten()
    if (p.isEmpty()) {
        map.tag = TripMapRenderState(
            viewportKey, initialized = false, points, metric, speedGreen, speedYellow,
            consumptionGreen, consumptionYellow, showFinish, requireFinalFinish,
            currentTripPosition = null,
            currentTripPositionMarker = null
        )
        map.invalidate()
        return
    }
    runs.filter { it.size > 1 }.forEach { run ->
        map.overlays += Polyline(map).apply {
            setPoints(run.map { GeoPoint(it.latitude, it.longitude) })
            color = AndroidColor.BLACK
            width = 12f
            outlinePaint.strokeCap = Paint.Cap.ROUND
            outlinePaint.strokeJoin = Paint.Join.ROUND
        }
    }
    runs.filter { it.size > 1 }.forEach { run ->
        run.zipWithNext().forEach { (from, to) ->
            val line = Polyline(map).apply {
                setPoints(listOf(GeoPoint(from.latitude, from.longitude), GeoPoint(to.latitude, to.longitude)))
                color = when (metric) {
                    TripMapMetric.SPEED -> routeColor(from.speedKmh, speedGreen.toDouble(), speedYellow.toDouble(), speed = true)
                    TripMapMetric.CONSUMPTION -> routeColor(from.consumptionKwhPer100Km, consumptionGreen.toDouble(), consumptionYellow.toDouble(), speed = false)
                }
                width = 8f
                outlinePaint.strokeCap = Paint.Cap.ROUND
                outlinePaint.strokeJoin = Paint.Join.ROUND
            }
            map.overlays += line
        }
    }
    map.overlays += tripMapMarker(map, p.first(), R.drawable.ic_trip_start_marker)
    if (showFinish && p.size > 1) {
        if (requireFinalFinish) {
            points.lastOrNull { !it.gap && it.final }
                ?.let { map.overlays += tripMapMarker(map, it, R.drawable.ic_trip_finish_marker) }
        } else {
            map.overlays += tripMapMarker(map, p.last(), R.drawable.ic_trip_finish_marker)
        }
    }
    val currentTripPositionMarker = updateCurrentTripPositionMarker(
        map = map,
        points = points,
        position = currentTripPosition,
        existing = priorRender?.currentTripPositionMarker
    )
    val shouldFitViewport = !preserveViewportOnUpdate || priorRender?.viewportKey != viewportKey || !priorRender.initialized
    map.tag = TripMapRenderState(
        viewportKey,
        initialized = if (shouldFitViewport) false else priorRender?.initialized == true,
        points,
        metric,
        speedGreen,
        speedYellow,
        consumptionGreen,
        consumptionYellow,
        showFinish,
        requireFinalFinish,
        currentTripPosition,
        currentTripPositionMarker
    )
    if (shouldFitViewport) {
        fitTripMapViewportWhenLaidOut(map, viewportKey, points, p)
    }
    map.invalidate()
}

private fun fitTripMapViewportWhenLaidOut(
    map: MapView,
    viewportKey: String,
    sourcePoints: List<TripRoutePointUi>,
    validPoints: List<TripRoutePointUi>
) {
    fun applyViewport() {
        if (map.width <= 0 || map.height <= 0) return
        val render = map.tag as? TripMapRenderState ?: return
        if (render.viewportKey != viewportKey || render.points !== sourcePoints || render.initialized) return
        if (validPoints.size == 1) {
            map.controller.setZoom(14.0)
            map.controller.setCenter(GeoPoint(validPoints.first().latitude, validPoints.first().longitude))
        } else {
            map.zoomToBoundingBox(
                BoundingBox.fromGeoPoints(validPoints.map { GeoPoint(it.latitude, it.longitude) }),
                true,
                64
            )
        }
        map.tag = render.copy(initialized = true)
        map.invalidate()
    }

    if (map.width > 0 && map.height > 0) {
        map.post(::applyViewport)
    } else {
        map.addOnFirstLayoutListener { _, left, top, right, bottom ->
            if (right > left && bottom > top) applyViewport()
        }
    }
}

private data class TripMapRenderState(
    val viewportKey: String,
    val initialized: Boolean,
    val points: List<TripRoutePointUi>,
    val metric: TripMapMetric,
    val speedGreen: Int,
    val speedYellow: Int,
    val consumptionGreen: Int,
    val consumptionYellow: Int,
    val showFinish: Boolean,
    val requireFinalFinish: Boolean,
    val currentTripPosition: CurrentTripPositionUi?,
    val currentTripPositionMarker: Marker?
)

private fun updateCurrentTripPositionMarker(
    map: MapView,
    points: List<TripRoutePointUi>,
    position: CurrentTripPositionUi?,
    existing: Marker?
): Marker? {
    val point = position?.let { selected ->
        points.lastOrNull { it.sequence == selected.sequence && !it.gap }
    }
    if (point == null || !point.latitude.isFinite() || !point.longitude.isFinite()) {
        existing?.let(map.overlays::remove)
        return null
    }
    return existing?.apply {
        this.position = GeoPoint(point.latitude, point.longitude)
    }?.also { marker ->
        if (!map.overlays.contains(marker)) map.overlays.add(marker)
    } ?: tripMapMarker(map, point, R.drawable.ic_trip_finish_marker).also { map.overlays.add(it) }
}

private fun tripMapMarker(map: MapView, point: TripRoutePointUi, drawableRes: Int): Marker =
    Marker(map).apply {
        position = GeoPoint(point.latitude, point.longitude)
        setAnchor(Marker.ANCHOR_CENTER, Marker.ANCHOR_CENTER)
        icon = map.context.getDrawable(drawableRes)
    }

@Composable
private fun TripEndpointLegend(iconRes: Int, label: String) {
    val p = LocalBydPalette.current
    Row(verticalAlignment = Alignment.CenterVertically) {
        Image(painterResource(iconRes), contentDescription = null, modifier = Modifier.size(20.dp))
        Spacer(Modifier.width(6.dp))
        Text(label, color = p.muted, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
    }
}

@Composable
private fun TripNoDataLegend(label: String) {
    val p = LocalBydPalette.current
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(
            Modifier
                .width(26.dp)
                .height(8.dp)
                .background(Color.Gray)
                .border(1.dp, Color.Black)
        )
        Spacer(Modifier.width(6.dp))
        Text(label, color = p.muted, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
    }
}

private val TripRouteGreen = Color(0xFF147A55)

private fun routeColor(value: Double?, green: Double, yellow: Double, speed: Boolean): Int = when {
    value == null -> AndroidColor.GRAY
    speed && value >= green -> TripRouteGreen.toArgb()
    speed && value > yellow -> AndroidColor.rgb(242, 195, 78)
    !speed && value <= green -> TripRouteGreen.toArgb()
    !speed && value <= yellow -> AndroidColor.rgb(242, 195, 78)
    else -> AndroidColor.rgb(255, 140, 140)
}

@Composable
private fun HaTab(
    state: DashboardState?,
    strings: UiStrings,
    mqttDraft: MqttDraft,
    influxDraft: InfluxDraft,
    actions: BydCollectorActions,
    actionUiState: BydCollectorActionUiState,
    session: UiSessionState,
    contentReady: Boolean,
    onOpenCleanup: () -> Unit
) {
    var mqttCredentialHeight by remember { mutableStateOf(0) }
    val credentialMinHeight = with(LocalDensity.current) { mqttCredentialHeight.toDp() }
    TabScrollColumn(AppTab.HA, session, contentReady) {
        Row(Modifier.fillMaxWidth().height(36.dp), verticalAlignment = Alignment.CenterVertically) {
            ScreenTitle(strings.haTab, strings.haSubtitle, modifier = Modifier.weight(1f))
            val tailnet = actionUiState.tailscale
            // The first real snapshot mounts the switch at its actual value, without an OFF-to-ON jump.
            if (tailnet.known) SwitchControlRow(
                SwitchToggle(tailnet.enabled, actions::onToggleHaTailscale,
                    enabled = !actionUiState.isPending("haTailscale"), pending = tailnet.pending || actionUiState.isPending("haTailscale")),
                Modifier.height(36.dp)
            ) {
                Text(strings.tailscale.toggle, color = LocalBydPalette.current.text, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                Spacer(Modifier.width(10.dp))
            } else Spacer(Modifier.width(280.dp))
            Spacer(Modifier.width(18.dp))
            SwitchControlRow(
                SwitchToggle(state?.haSharedCategoriesEnabled == true, actions::onToggleSharedCategories,
                    enabled = state?.influxEnabled != true && !actionUiState.isPending("sharedCategories")),
                Modifier.height(36.dp)
            ) {
                Text(strings.sharedCategories, color = LocalBydPalette.current.text, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                Spacer(Modifier.width(10.dp))
            }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            MqttCard(state, strings, mqttDraft, actions, actionUiState, Modifier.weight(1f),
                onOpenCleanup, { mqttCredentialHeight = it })
            InfluxCard(state, strings, influxDraft, actions, actionUiState, Modifier.weight(1f), credentialMinHeight)
        }
    }
}

@Composable
private fun MqttCleanupDialog(
    strings: UiStrings,
    state: MqttCleanupUiState,
    running: Boolean,
    onConfirm: (MqttCleanupSelection) -> Unit,
    onRefresh: () -> Unit,
    onDismiss: () -> Unit
) {
    val p = LocalBydPalette.current
    var selected by remember { mutableStateOf<MqttCleanupGroup?>(null) }
    val dismiss = { if (selected != null) selected = null else onDismiss() }
    Dialog(onDismissRequest = dismiss,
        properties = DialogProperties(dismissOnClickOutside = false, usePlatformDefaultWidth = false)) {
        Box(Modifier.fillMaxSize().background(p.background.copy(alpha = 0.82f)), contentAlignment = Alignment.Center) {
            ModalInputBlocker()
            Column(Modifier.widthIn(max = 760.dp).fillMaxWidth(0.90f)
                .background(p.panel, Rounded8).border(1.dp, p.border, Rounded8).padding(18.dp)
                .heightIn(max = 520.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                val confirmation = selected
                Text(if (confirmation == null) strings.haIdentity.mqttCleanupTitle else strings.haIdentity.mqttCleanupConfirm,
                    color = p.text, fontSize = 19.sp, fontWeight = FontWeight.SemiBold)
                Text(strings.haIdentity.mqttCleanupScope, color = p.muted, fontSize = 12.sp)
                if (running) Text(strings.haIdentity.mqttCleanupRunning, color = p.yellow, fontSize = 12.sp)
                if (confirmation == null) {
                    val singleCurrent = state.groups.singleOrNull()?.current == true
                    if (state.loading && !singleCurrent) Text(strings.loading, color = p.muted, fontSize = 13.sp)
                    state.error?.let { Text(operationFailureMessage(strings, "mqttCleanup", it), color = p.red, fontSize = 13.sp) }
                    Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (!state.loading && state.error == null && state.groups.isEmpty()) {
                            Text(strings.haIdentity.mqttCleanupEmpty, color = p.muted, fontSize = 13.sp)
                        }
                        state.groups.forEach { group ->
                            key(group.deviceId) {
                                Row(Modifier.fillMaxWidth().heightIn(min = 64.dp)
                                    .border(1.dp, p.border, ControlShape).padding(10.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                                    Column(Modifier.weight(1f)) {
                                        Text(group.identityLine(), modifier = Modifier.horizontalScroll(rememberScrollState()),
                                            color = p.text, fontSize = 13.sp, fontFamily = FontFamily.Monospace, maxLines = 1)
                                        if (singleCurrent) {
                                            // Keep one metadata line from the first frame; additional IDs may expand the modal.
                                            Text(buildAnnotatedString {
                                                append(when (group.state) {
                                                    "loading" -> strings.loading
                                                    "no_history" -> strings.haIdentity.mqttCleanupEmpty
                                                    else -> "${strings.haIdentity.mqttCleanupTopics}: ${group.topicCount}"
                                                })
                                                if (group.uncertainCount > 0) withStyle(SpanStyle(color = p.yellow)) {
                                                    append(" | ${strings.haIdentity.mqttCleanupUnknown}: ${group.uncertainCount}")
                                                }
                                            }, modifier = Modifier.horizontalScroll(rememberScrollState()),
                                                color = p.muted, fontSize = 12.sp, minLines = 1, maxLines = 1)
                                        } else {
                                            if (group.state != "loading") Text(if (group.state == "no_history") strings.haIdentity.mqttCleanupEmpty
                                                else "${strings.haIdentity.mqttCleanupTopics}: ${group.topicCount}", color = p.muted, fontSize = 12.sp)
                                            if (group.uncertainCount > 0) Text("${strings.haIdentity.mqttCleanupUnknown}: ${group.uncertainCount}", color = p.yellow, fontSize = 12.sp)
                                        }
                                        if (group.current) Text(strings.haIdentity.mqttCleanupCurrent, color = p.green, fontSize = 12.sp)
                                        group.error?.let { Text(operationFailureDetail(strings, it), color = p.red, fontSize = 12.sp) }
                                    }
                                    MqttIdentityDeleteButton("${strings.haIdentity.mqttCleanupDelete}: ${group.deviceId}",
                                        enabled = !group.current && !running && !state.loading && state.error == null,
                                        onClick = { selected = group })
                                }
                            }
                        }
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        ActionButton(strings.haIdentity.mqttCleanupRefresh, onRefresh, Modifier.weight(1f), enabled = !state.loading)
                        ActionButton(strings.close, dismiss, Modifier.weight(1f))
                    }
                } else {
                    Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(14.dp)) {
                        Text(confirmation.identityLine(), modifier = Modifier.horizontalScroll(rememberScrollState()),
                            color = p.text, fontSize = 13.sp, fontFamily = FontFamily.Monospace, maxLines = 1)
                        Text("${strings.haIdentity.mqttCleanupTopics}: ${confirmation.topicCount}", color = p.muted, fontSize = 13.sp)
                        if (confirmation.uncertainCount > 0) Text("${strings.haIdentity.mqttCleanupUnknown}: ${confirmation.uncertainCount}", color = p.yellow, fontSize = 12.sp)
                        Text(strings.haIdentity.mqttCleanupWarning, color = p.red, fontSize = 13.sp)
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        ActionButton(strings.haIdentity.mqttCleanupDelete, {
                            onConfirm(confirmation.selection)
                            selected = null
                        }, Modifier.weight(1f), danger = true,
                            enabled = !running && !state.loading && state.error == null &&
                                state.groups.any { it.selection == confirmation.selection && !it.current })
                        ActionButton(strings.cancel, dismiss, Modifier.weight(1f))
                    }
                }
            }
            RuntimeDialogRecoveryShield("mqtt-cleanup")
        }
    }
}

@Composable
private fun MqttIdentityDeleteButton(description: String, enabled: Boolean, onClick: () -> Unit) {
    val p = LocalBydPalette.current
    val interaction = remember { MutableInteractionSource() }
    val press = rememberForcedPressClick(enabled, onClick)
    Box(Modifier.size(42.dp).pressScaleModifier(interaction, enabled, forcePressed = press.visualPressed)
        .clip(ControlShape).background(if (enabled) p.redSoft.copy(alpha = 0.56f) else Color.Transparent)
        .border(1.dp, if (enabled) p.red else p.borderStrong, ControlShape)
        .clickable(enabled = enabled && !press.locked, interactionSource = interaction, indication = null,
            role = Role.Button, onClick = press.onClick), contentAlignment = Alignment.Center) {
        DeleteIcon(description, if (enabled) p.red else p.muted, Modifier.size(20.dp))
    }
}

@Composable
private fun MqttCard(
    state: DashboardState?,
    strings: UiStrings,
    draft: MqttDraft,
    actions: BydCollectorActions,
    actionUiState: BydCollectorActionUiState,
    modifier: Modifier,
    onOpenCleanup: () -> Unit,
    onCredentialHeight: (Int) -> Unit
) {
    val connection by CollectorService.mqttConnection.state.collectAsStateWithLifecycle()
    val status = ChannelStatusFormatter.display(state?.mqttRuntimeStatus, state?.mqttTransfer, strings)
    val controls = ChannelStatusFormatter.controls(state?.mqttRuntimeStatus ?: RuntimeActionStatus.STOPPED,
        connection.owned, connection.stopping, actionUiState.mqttTest)
    SectionCard(
        title = "MQTT",
        trailing = { StatusPill(status.text, status.kind, compact = true) },
        modifier = modifier
    ) {
        ChannelButtons(
            strings,
            onStart = actions::onStartMqtt,
            onStop = actions::onStopMqtt,
            onTest = actions::onTestMqtt,
            runtimeStatus = state?.mqttRuntimeStatus ?: RuntimeActionStatus.STOPPED,
            testInFlight = actionUiState.mqttTest,
            connectionOwned = connection.owned,
            connectionStopping = connection.stopping,
            cleanupInFlight = actionUiState.mqttCleanup,
            startPending = actionUiState.isPending("mqttStart"),
            stopPending = actionUiState.isPending("mqttStop")
        )
        ChannelQueueRow(strings, "${formatCount(state?.mqttPendingCount ?: -1L)} ${strings.messages}",
            state?.mqttAutoStartEnabled == true, actions::onToggleMqttAutoStart,
            enabled = !actionUiState.isPending("mqttAuto"))
        if (actionUiState.isPending("mqttSave")) {
            Text(strings.loading, color = LocalBydPalette.current.muted, fontSize = 12.sp)
        }
        CategoryGrid(strings.mqttCategories, state?.mqttEnabledCategories.orEmpty(),
            enabled = controls.edit && !actionUiState.isPending("mqttCategory"), strings = strings) { category ->
            actions.onToggleMqttCategory(category, !state?.mqttEnabledCategories.orEmpty().contains(category))
        }
        val editIdentity = controls.edit && !actionUiState.mqttCleanup &&
            !actionUiState.isPending("mqttStart")
        CredentialGridMqtt(strings, draft, actions, connection.activeRoute, editIdentity,
            Modifier.onGloballyPositioned { onCredentialHeight(it.size.height) })
        MqttIdentityFields(strings, draft, actions, editIdentity)
        if (connection.owned) Text(strings.stopChannelToEdit, color = LocalBydPalette.current.muted, fontSize = 12.sp)
        ActionButton(strings.haIdentity.mqttCleanupButton, onOpenCleanup, Modifier.fillMaxWidth())
        if (actionUiState.mqttCleanup) Text(strings.haIdentity.mqttCleanupRunning, color = LocalBydPalette.current.yellow, fontSize = 12.sp)
    }
}

@Composable
private fun InfluxCard(
    state: DashboardState?,
    strings: UiStrings,
    draft: InfluxDraft,
    actions: BydCollectorActions,
    actionUiState: BydCollectorActionUiState,
    modifier: Modifier,
    credentialMinHeight: Dp
) {
    val connection by CollectorService.influxConnection.state.collectAsStateWithLifecycle()
    val status = ChannelStatusFormatter.display(state?.influxRuntimeStatus, state?.influxTransfer, strings)
    val controls = ChannelStatusFormatter.controls(state?.influxRuntimeStatus ?: RuntimeActionStatus.STOPPED,
        connection.owned, connection.stopping, actionUiState.influxTest)
    SectionCard(
        title = "InfluxDB",
        trailing = { StatusPill(status.text, status.kind, compact = true) },
        modifier = modifier
    ) {
        ChannelButtons(
            strings,
            onStart = actions::onStartInflux,
            onStop = actions::onStopInflux,
            onTest = actions::onTestInflux,
            runtimeStatus = state?.influxRuntimeStatus ?: RuntimeActionStatus.STOPPED,
            testInFlight = actionUiState.influxTest,
            connectionOwned = connection.owned,
            connectionStopping = connection.stopping,
            startPending = actionUiState.isPending("influxStart"),
            stopPending = actionUiState.isPending("influxStop")
        )
        ChannelQueueRow(strings, "${formatCount(state?.influxPendingRows ?: -1L)} ${strings.points}",
            state?.influxAutoStartEnabled == true, actions::onToggleInfluxAutoStart,
            enabled = !actionUiState.isPending("influxAuto"))
        if (actionUiState.isPending("influxSave")) {
            Text(strings.loading, color = LocalBydPalette.current.muted, fontSize = 12.sp)
        }
        CategoryGrid(
            strings.influxCategories,
            if (state?.haSharedCategoriesEnabled == true) state.mqttEnabledCategories else state?.influxEnabledCategories.orEmpty(),
            enabled = controls.edit && state?.haSharedCategoriesEnabled != true && !actionUiState.isPending("influxCategory"),
            strings = strings
        ) { category ->
            actions.onToggleInfluxCategory(category, !state?.influxEnabledCategories.orEmpty().contains(category))
        }
        CredentialGridInflux(strings, draft, actions, connection.activeRoute,
            controls.edit && !actionUiState.isPending("influxStart"),
            Modifier.heightIn(min = credentialMinHeight))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            TextInput(strings.haIdentity.influxVehicleId, draft.vehicleId,
                { actions.onInfluxDraftChanged(draft.copy(vehicleId = it)) },
                Modifier.weight(1f), enabled = controls.edit && !actionUiState.isPending("influxStart"))
            Spacer(Modifier.weight(1f))
        }
        if (connection.owned) Text(strings.stopChannelToEdit, color = LocalBydPalette.current.muted, fontSize = 12.sp)
    }
}

@Composable
private fun ChannelQueueRow(
    strings: UiStrings,
    pendingText: String,
    autoStart: Boolean,
    onAutoStartChanged: (Boolean) -> Unit,
    enabled: Boolean = true
) {
    Row(
        modifier = Modifier.fillMaxWidth().height(42.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        SwitchControlRow(SwitchToggle(autoStart, onAutoStartChanged, enabled = enabled), Modifier.weight(1f).height(42.dp)) {
            Text(strings.autoStart, color = LocalBydPalette.current.text, fontSize = 14.sp,
                fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
        }
        ReadOnlyPathField("${strings.queued}:   $pendingText", Modifier.weight(1f).padding(horizontal = 24.dp))
    }
}

@Composable
private fun ChannelButtons(
    strings: UiStrings,
    onStart: () -> Unit,
    onStop: () -> Unit,
    onTest: () -> Unit,
    runtimeStatus: RuntimeActionStatus,
    testInFlight: Boolean,
    connectionOwned: Boolean = false,
    connectionStopping: Boolean = false,
    cleanupInFlight: Boolean = false,
    startPending: Boolean = false,
    stopPending: Boolean = false
) {
    val starting = runtimeStatus == RuntimeActionStatus.STARTING ||
        (connectionOwned && runtimeStatus == RuntimeActionStatus.STOPPED)
    val controls = ChannelStatusFormatter.controls(runtimeStatus, connectionOwned, connectionStopping, testInFlight)
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        ActionButton(
            if (starting) strings.starting else strings.start,
            onStart,
            primary = true,
            enabled = controls.start && !cleanupInFlight && !startPending,
            modifier = Modifier.weight(1f)
        )
        ActionButton(
            if (connectionStopping || runtimeStatus == RuntimeActionStatus.STOPPING) strings.stopping else strings.stop,
            onStop,
            enabled = (controls.stop || startPending) && !stopPending,
            modifier = Modifier.weight(1f)
        )
        ActionButton(
            if (testInFlight) strings.loading else strings.testConnection,
            onTest,
            enabled = !testInFlight && !cleanupInFlight,
            modifier = Modifier.weight(1f)
        )
    }
}

@Composable
private fun CategoryGrid(
    title: String,
    selected: Set<String>,
    enabled: Boolean,
    strings: UiStrings,
    onToggle: (String) -> Unit
) {
    Text(title, color = LocalBydPalette.current.muted, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
    val categoryRows = remember(strings) {
        listOf(
            "battery" to strings.battery,
            "motion" to strings.motion,
            "body" to strings.body,
            "climate" to strings.climate,
            "safety" to strings.safety,
            "location" to strings.location
        ).chunked(3)
    }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        categoryRows.forEach { row ->
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                row.forEach { (key, label) ->
                    CategoryChip(label, selected.contains(key), enabled, { onToggle(key) }, modifier = Modifier.weight(1f))
                }
            }
        }
    }
}

@Composable
private fun CredentialGridMqtt(
    strings: UiStrings, draft: MqttDraft, actions: BydCollectorActions,
    activeRoute: HaEndpointProfile?, enabled: Boolean, modifier: Modifier = Modifier
) {
    Column(modifier, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        val alternative = draft.editingProfile == HaEndpointProfile.ALTERNATIVE
        HaEndpointFields(strings, "MQTT", draft.editingProfile, activeRoute, enabled,
            if (alternative) draft.alternativeHost else draft.host,
            if (alternative) draft.alternativePort else draft.port, "1883",
            { actions.onMqttDraftChanged(if (alternative) draft.copy(alternativeHost = it) else draft.copy(host = it)) },
            { actions.onMqttDraftChanged(if (alternative) draft.copy(alternativePort = it) else draft.copy(port = it)) },
            { actions.onMqttDraftChanged(draft.copy(editingProfile = it)) })
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            TextInput(strings.username, draft.username, { actions.onMqttDraftChanged(draft.copy(username = it)) }, Modifier.weight(1f), enabled = enabled)
            TextInput(
                strings.password,
                draft.password,
                { actions.onMqttDraftChanged(draft.copy(password = it)) },
                Modifier.weight(1f),
                password = true,
                enabled = enabled,
                showPasswordContentDescription = strings.showSecret,
                hidePasswordContentDescription = strings.hideSecret
            )
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            TextInput(strings.clientId, draft.clientId, { actions.onMqttDraftChanged(draft.copy(clientId = it)) }, Modifier.weight(1f), enabled = enabled)
            TextInput(strings.topicPrefix, draft.topicPrefix, { actions.onMqttDraftChanged(draft.copy(topicPrefix = it)) }, Modifier.weight(1f), enabled = enabled)
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            TextInput(strings.discoveryPrefix, draft.discoveryPrefix, { actions.onMqttDraftChanged(draft.copy(discoveryPrefix = it)) }, Modifier.weight(1f), enabled = enabled)
            Spacer(Modifier.weight(1f))
        }
    }
}

@Composable
private fun MqttIdentityFields(strings: UiStrings, draft: MqttDraft, actions: BydCollectorActions, enabled: Boolean) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            TextInput(strings.haIdentity.deviceId, draft.deviceId, { actions.onMqttDraftChanged(draft.copy(deviceId = it)) }, Modifier.weight(1f), enabled = enabled)
            TextInput(strings.haIdentity.deviceIdentifier, draft.deviceIdentifier, { actions.onMqttDraftChanged(draft.copy(deviceIdentifier = it)) }, Modifier.weight(1f), enabled = enabled)
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            TextInput(strings.haIdentity.deviceName, draft.deviceName, { actions.onMqttDraftChanged(draft.copy(deviceName = it)) }, Modifier.weight(1f), enabled = enabled)
            TextInput(strings.haIdentity.deviceModel, draft.deviceModel, { actions.onMqttDraftChanged(draft.copy(deviceModel = it)) }, Modifier.weight(1f), enabled = enabled)
        }
        val validId = HaMqttConfig.isValidDeviceId(draft.deviceId)
        Text(if (validId) strings.haIdentity.mqttDeviceIdHint else strings.haIdentity.invalidMqttDeviceId,
            color = if (validId) LocalBydPalette.current.muted else LocalBydPalette.current.red, fontSize = 12.sp)
        Text(strings.haIdentity.mqttIdentityWarning, color = LocalBydPalette.current.yellow, fontSize = 12.sp)
    }
}

@Composable
private fun HaEndpointFields(
    strings: UiStrings, channel: String, editing: HaEndpointProfile, active: HaEndpointProfile?,
    enabled: Boolean, host: String, port: String, portHint: String,
    onHost: (String) -> Unit, onPort: (String) -> Unit, onProfile: (HaEndpointProfile) -> Unit
) {
    val p = LocalBydPalette.current
    val focus = LocalFocusManager.current
    val interactionSource = remember { MutableInteractionSource() }
    var expanded by remember { mutableStateOf(false) }
    LaunchedEffect(enabled) { if (!enabled) { expanded = false; focus.clearFocus() } }
    fun name(profile: HaEndpointProfile) = if (profile == HaEndpointProfile.PRIMARY) strings.primaryProfile else strings.alternativeProfile
    val suffix = "${name(editing)} · ${strings.activeProfile}: ${active?.let(::name) ?: "—"}"
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Box(Modifier.weight(1f)) {
            TextInput("${strings.host} · $suffix", host, onHost, enabled = enabled,
                placeholder = if (editing == HaEndpointProfile.PRIMARY) "192.168.x.y" else "100.x.y.z",
                trailing = {
                    Box(Modifier.size(32.dp).pressScaleModifier(interactionSource, enabled).clip(Rounded8)
                        .semantics { contentDescription = "$channel ${strings.connectionProfile}" }
                        .clickable(enabled = enabled, interactionSource = interactionSource, indication = null, role = Role.Button) {
                            focus.clearFocus(); expanded = !expanded
                        },
                        contentAlignment = Alignment.Center) { DisclosureMark(true) }
                })
            DropdownMenu(expanded && enabled, { expanded = false }, modifier = Modifier.width(216.dp).background(p.panel)) {
                HaEndpointProfile.entries.forEach { profile ->
                    DropdownMenuItem(
                        text = { Text(name(profile), color = p.text, fontSize = 13.sp) },
                        onClick = { if (enabled) onProfile(profile); expanded = false },
                        modifier = Modifier.background(if (profile == editing) p.active else Color.Transparent)
                    )
                }
            }
        }
        TextInput("${strings.port} · $suffix", port, onPort, Modifier.weight(1f), enabled = enabled,
            keyboardType = KeyboardType.Number, placeholder = portHint)
    }
}

@Composable
private fun CredentialGridInflux(
    strings: UiStrings, draft: InfluxDraft, actions: BydCollectorActions,
    activeRoute: HaEndpointProfile?, enabled: Boolean, modifier: Modifier = Modifier
) {
    Column(modifier, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        val alternative = draft.editingProfile == HaEndpointProfile.ALTERNATIVE
        HaEndpointFields(strings, "InfluxDB", draft.editingProfile, activeRoute, enabled,
            if (alternative) draft.alternativeHost else draft.host,
            if (alternative) draft.alternativePort else draft.port, "8086",
            { actions.onInfluxDraftChanged(if (alternative) draft.copy(alternativeHost = it) else draft.copy(host = it)) },
            { actions.onInfluxDraftChanged(if (alternative) draft.copy(alternativePort = it) else draft.copy(port = it)) },
            { actions.onInfluxDraftChanged(draft.copy(editingProfile = it)) })
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            TextInput(strings.username, draft.username, { actions.onInfluxDraftChanged(draft.copy(username = it)) }, Modifier.weight(1f), enabled = enabled)
            TextInput(
                strings.password,
                draft.password,
                { actions.onInfluxDraftChanged(draft.copy(password = it)) },
                Modifier.weight(1f),
                password = true,
                enabled = enabled,
                showPasswordContentDescription = strings.showSecret,
                hidePasswordContentDescription = strings.hideSecret
            )
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            TextInput(strings.databaseField, draft.database, { actions.onInfluxDraftChanged(draft.copy(database = it)) }, Modifier.weight(1f), enabled = enabled)
            TextInput(strings.measurement, draft.measurement, { actions.onInfluxDraftChanged(draft.copy(measurement = it)) }, Modifier.weight(1f), enabled = enabled)
        }
    }
}

@Composable
private fun TelegramTab(
    strings: UiStrings,
    language: UiLanguage,
    uiState: TelegramUiState,
    actions: TelegramUiActions,
    actionUiState: BydCollectorActionUiState,
    session: UiSessionState
) {
    var config by remember(uiState.config) { mutableStateOf(uiState.config) }
    val updateConfig: (TelegramConfig) -> Unit = { next ->
        config = next
        actions.onConfigChanged(next)
    }

    val messageStates = rememberSaveableStateHolder()
    fun selectCommands(selected: Boolean) {
        if (selected == session.telegramCommandsSelected) return
        if (session.telegramCommandsSelected) session.telegramCommandsScroll = session.scrollOffset(AppTab.TELEGRAM)
        else session.telegramAutomaticScroll = session.scrollOffset(AppTab.TELEGRAM)
        session.telegramCommandsSelected = selected
        session.updateScrollOffset(AppTab.TELEGRAM, if (selected) session.telegramCommandsScroll else session.telegramAutomaticScroll)
    }
    key(session.telegramCommandsSelected) {
    TabScrollColumn(AppTab.TELEGRAM, session, contentReady = true) {
        ScreenTitle(strings.telegram.tab, strings.telegram.subtitle)
        TelegramConnectionCard(
            strings = strings,
            config = config,
            testStatus = uiState.testStatus,
            language = language,
            commandStatus = uiState.commandStatus,
            clearPending = actionUiState.isPending("telegramClear"),
            testPending = actionUiState.isPending("telegramTest"),
            onConfigChanged = updateConfig,
            onClearBotToken = actions.onClearBotToken,
            onTestConnection = actions.onTestConnection
        )
        SegmentedControl(
            left = if (language == UiLanguage.UK) "Автоматичні повідомлення" else "Automatic notifications",
            right = if (language == UiLanguage.UK) "Команди бота" else "Bot commands",
            leftSelected = !session.telegramCommandsSelected,
            onLeft = { selectCommands(false) }, onRight = { selectCommands(true) },
            leftWidth = 260.dp, rightWidth = 190.dp, animateSelection = true)
        messageStates.SaveableStateProvider(session.telegramCommandsSelected) {
        if (session.telegramCommandsSelected) {
            TelegramCommand.entries.chunked(2).forEach { row ->
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.Top) {
                    row.forEach { command -> TelegramCommandCard(strings, language, command, config, updateConfig, Modifier.weight(1f)) }
                    if (row.size == 1) Spacer(Modifier.weight(1f))
                }
            }
        } else TelegramMessageDefinitionRows.forEach { messages ->
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.Top
            ) {
                messages.forEach { message ->
                    TelegramMessageCard(
                        strings = strings,
                        definition = message,
                        config = config,
                        tripTemplateLimitState = uiState.tripTemplateLimitState,
                        onConfigChanged = updateConfig,
                        modifier = Modifier.weight(1f)
                    )
                }
                if (messages.size == 1) Spacer(Modifier.weight(1f))
            }
        }
        }
    }
    }
}

@Composable
private fun TelegramConnectionCard(
    strings: UiStrings,
    language: UiLanguage,
    commandStatus: String?,
    config: TelegramConfig,
    testStatus: TelegramTestStatus,
    clearPending: Boolean,
    testPending: Boolean,
    onConfigChanged: (TelegramConfig) -> Unit,
    onClearBotToken: () -> Unit,
    onTestConnection: () -> Unit
) {
    var draft by remember { mutableStateOf(com.bydcollector.collector.telegram.TelegramCredentialDraft(config.botToken, config.chatId)) }
    LaunchedEffect(config.botToken, config.chatId) { draft = draft.refresh(config.botToken, config.chatId) }
    fun finishEdit(): Boolean {
        val completed = draft.finish()
        draft = completed.draft
        if (completed.draft.issue != null) return false
        if (completed.changed) onConfigChanged(config.copy(
            botToken = completed.token ?: config.botToken, chatId = completed.chat ?: config.chatId))
        return true
    }
    val latestFinish by rememberUpdatedState({ finishEdit() })
    DisposableEffect(Unit) { onDispose { latestFinish() } }
    SectionCard(title = strings.telegram.connection, modifier = Modifier.fillMaxWidth()) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
        SwitchControlRow(
            SwitchToggle(config.enabled, { onConfigChanged(config.copy(enabled = it)) }),
            modifier = Modifier.weight(1f).height(42.dp)
        ) {
            Text(
                strings.telegram.enable,
                color = LocalBydPalette.current.text,
                fontSize = 14.sp,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.weight(1f)
            )
        }
        Box(Modifier.width(1.dp).height(32.dp).background(LocalBydPalette.current.border))
        SwitchControlRow(
            SwitchToggle(config.commandsEnabled, { onConfigChanged(config.copy(commandsEnabled = it)) }, enabled = config.enabled),
            modifier = Modifier.weight(1f).height(42.dp).graphicsLayer { alpha = if (config.enabled) 1f else 0.62f }
        ) {
            Text(if (language == UiLanguage.UK) "Команди бота" else "Bot commands", color = LocalBydPalette.current.text,
                fontSize = 14.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
        }
        Box(Modifier.width(1.dp).height(32.dp).background(LocalBydPalette.current.border))
        Row(Modifier.weight(1f).height(42.dp), horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
            ActionButton(text = if (language == UiLanguage.UK) "Тест" else "Test", onClick = {
                if (finishEdit()) onTestConnection()
            }, primary = true,
                enabled = (config.botTokenSet || draft.token.isNotBlank()) && draft.chat.isNotBlank() &&
                    testStatus != TelegramTestStatus.TESTING && !testPending && !clearPending,
                modifier = Modifier.weight(1f))
            StatusPill(text = telegramTestStatusText(testStatus, strings.telegram), kind = telegramTestStatusKind(testStatus), compact = true)
        }
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.Bottom
        ) {
            TextInput(
                label = strings.telegram.botToken,
                value = draft.token,
                onValueChange = { draft = draft.editToken(it) },
                modifier = Modifier.weight(1f),
                password = true,
                placeholder = if (config.botTokenSet) "********" else "123456789:AA...",
                showPasswordContentDescription = strings.showSecret,
                hidePasswordContentDescription = strings.hideSecret,
                clearContentDescription = strings.telegram.clearBotToken,
                onClear = ({
                    draft = draft.copy(token = "", tokenEdited = false, issue = null)
                    onConfigChanged(config.copy(botToken = ""))
                    onClearBotToken()
                }).takeUnless { clearPending },
                showClearWhenEmpty = config.botTokenSet,
                onEditingFinished = { finishEdit() }
            )
            TextInput(
                label = strings.telegram.chatId,
                value = draft.chat,
                onValueChange = { draft = draft.editChat(it) },
                modifier = Modifier.weight(1f),
                placeholder = "-1001234567890",
                onEditingFinished = { finishEdit() }
            )
        }
        val message = draft.issue ?: commandStatus.takeIf {
            config.enabled && config.commandsEnabled && !draft.tokenEdited && !draft.chatEdited
        }
        telegramReceiveMessage(strings, message)?.let {
            Text(it, color = LocalBydPalette.current.red, fontSize = 12.sp)
        }
    }
}

@Composable
private fun TelegramTemplateActions(
    strings: UiStrings,
    title: String,
    changed: Boolean,
    onReset: () -> Unit,
    onPick: (() -> Unit)?,
    locationStatus: String? = null,
    onLocation: () -> Unit = {}
) {
    val p = LocalBydPalette.current
    val labels = strings.telegram
    val focus = LocalFocusManager.current
    var confirming by remember { mutableStateOf(false) }
    Row(
        modifier = Modifier.fillMaxWidth().height(42.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (locationStatus == null) {
            Text(labels.messageTemplate, color = p.muted, fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
        }
        ActionButton(
            text = labels.resetTemplate,
            onClick = {
                focus.clearFocus()
                confirming = true
            },
            modifier = Modifier.width(128.dp).height(38.dp),
            enabled = changed,
            icon = Icons.Outlined.Refresh
        )
        if (locationStatus != null) {
            ActionButton(strings.sendLocation, onLocation, Modifier.weight(1f))
            NumericInput(value = locationStatus, modifier = Modifier.width(132.dp),
                emphasized = true, textAlign = TextAlign.Center)
        } else {
            Spacer(Modifier.weight(1f))
        }
        if (onPick != null) {
            ActionButton("{}", onPick, Modifier.width(48.dp).height(38.dp))
        }
    }
    if (confirming) {
        val dismiss = { confirming = false }
        Dialog(onDismissRequest = dismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
            Box {
                Column(
                    modifier = Modifier.width(480.dp).background(p.panel, Rounded8)
                        .border(1.dp, p.borderStrong, Rounded8).padding(18.dp),
                    verticalArrangement = Arrangement.spacedBy(14.dp)
                ) {
                    Text(labels.resetTemplateTitle, color = p.text, fontSize = 19.sp, fontWeight = FontWeight.SemiBold)
                    Text(labels.resetTemplateMessage.format(title), color = p.text, fontSize = 14.sp, lineHeight = 19.sp)
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        ActionButton(labels.resetTemplate, {
                            dismiss()
                            onReset()
                        }, Modifier.weight(1f), danger = true)
                        ActionButton(strings.cancel, dismiss, Modifier.weight(1f))
                    }
                }
                RuntimeDialogRecoveryShield("telegram-reset")
            }
        }
    }
}

@Composable
private fun TelegramMessageCard(
    strings: UiStrings,
    definition: TelegramMessageDefinition,
    config: TelegramConfig,
    tripTemplateLimitState: TelegramPayloadLimitState,
    onConfigChanged: (TelegramConfig) -> Unit,
    modifier: Modifier = Modifier
) {
    val localized = strings.telegram.messages.getValue(definition.type)
    val messageConfig = config.messages[definition.type]
        ?: TelegramMessageConfig(template = localized.defaultTemplate)
    val isTrip = definition.type == TelegramMessageType.TRIP_SUMMARY
    fun editorValue(text: String) = TextFieldValue(text, TextRange(if (isTrip) 0 else text.length))
    var template by remember(definition.type) { mutableStateOf(editorValue(messageConfig.template)) }
    var showVariablePicker by remember(definition.type) { mutableStateOf(false) }
    var showLocationSettings by remember(definition.type) { mutableStateOf(false) }

    LaunchedEffect(messageConfig.template) {
        if (template.text != messageConfig.template) {
            template = editorValue(messageConfig.template)
        }
    }

    val templateLimitWarning = if (definition.type == TelegramMessageType.TRIP_SUMMARY) {
        val limitState = if (TelegramTemplateRenderer.validate(TelegramEventType.TRIP_SUMMARY, template.text)
                .any { it.kind == TelegramTemplateErrorKind.TOO_LONG }
        ) {
            TelegramPayloadLimitState.TEMPLATE
        } else {
            tripTemplateLimitState
        }
        when (limitState) {
            TelegramPayloadLimitState.NONE -> null
            TelegramPayloadLimitState.TEMPLATE -> strings.telegram.templateLimitWarning
            TelegramPayloadLimitState.WITH_LOCATION -> strings.telegram.templateLimitWithLocation
        }
    } else {
        null
    }

    fun updateMessage(next: TelegramMessageConfig) {
        onConfigChanged(config.copy(messages = config.messages + (definition.type to next)))
    }

    SectionCard(
        title = localized.title,
        headerWarning = templateLimitWarning,
        headerToggle = SwitchToggle(messageConfig.enabled, { updateMessage(messageConfig.copy(enabled = it)) }),
        modifier = modifier
    ) {
        val setting = telegramNumberSetting(definition.type, config, strings.telegram, onConfigChanged)
        if (definition.type == TelegramMessageType.CHARGING_PROGRESS) {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                TelegramNumberStepper(requireNotNull(setting))
                TelegramEtaSelector(strings.telegram.acForecast, strings.telegram, config.acEtaSelection) {
                    onConfigChanged(config.copy(acEtaSelection = it))
                }
                TelegramEtaSelector(strings.telegram.dcForecast, strings.telegram, config.dcEtaSelection) {
                    onConfigChanged(config.copy(dcEtaSelection = it))
                }
            }
        } else if (definition.type == TelegramMessageType.CHARGING_STARTED) {
            Spacer(Modifier.height(150.dp))
        } else if (setting != null) {
            TelegramNumberStepper(setting)
        } else {
            Spacer(Modifier.height(42.dp))
        }
        TelegramTemplateActions(
            strings = strings,
            title = localized.title,
            changed = template.text != localized.defaultTemplate,
            onReset = {
                template = editorValue(localized.defaultTemplate)
                updateMessage(messageConfig.copy(template = localized.defaultTemplate, usesDefaultTemplate = true))
            },
            onPick = { showVariablePicker = true },
            locationStatus = when {
                !isTrip -> null
                !config.sendLocation -> strings.telegram.locationStatusNo
                else -> strings.telegram.locationStatusYes.format(Integer.bitCount(config.navigatorMask and TelegramNavigatorMask.ALL))
            },
            onLocation = { showLocationSettings = true }
        )
        TextValueInput(
            label = "",
            value = template,
            placeholder = strings.telegram.messagePlaceholder,
            onValueChange = { next ->
                template = next
                updateMessage(messageConfig.copy(template = next.text, usesDefaultTemplate = false))
            },
            multiline = true,
            modifier = Modifier.fillMaxWidth()
        )
    }

    if (showVariablePicker) {
        TelegramVariableDialog(
            strings = strings,
            variables = definition.variableKeys.map { key ->
                "{$key}" to strings.telegram.variableDescriptions.getValue(key)
            },
            onSelect = { token ->
                val next = insertTelegramTemplateVariable(template, token)
                template = next
                updateMessage(messageConfig.copy(template = next.text, usesDefaultTemplate = false))
                showVariablePicker = false
            },
            onDismiss = { showVariablePicker = false }
        )
    }

    if (showLocationSettings) {
        TelegramLocationDialog(
            strings = strings.telegram,
            enabled = config.sendLocation,
            navigatorMask = config.navigatorMask,
            onApply = { enabled, mask ->
                onConfigChanged(config.copy(sendLocation = enabled, navigatorMask = mask))
                showLocationSettings = false
            },
            onDismiss = { showLocationSettings = false }
        )
    }
}

@Composable
private fun TelegramEtaSelector(
    label: String,
    strings: TelegramStrings,
    selection: ChargingEtaSelection,
    onSelected: (ChargingEtaSelection) -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth().height(42.dp),
        horizontalArrangement = Arrangement.spacedBy(7.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            label,
            color = LocalBydPalette.current.text,
            fontSize = 13.sp,
            fontWeight = FontWeight.SemiBold,
            modifier = Modifier.weight(1f),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
        SegmentedControl(
            left = strings.forecastVehicle,
            right = strings.forecastCalculated,
            leftSelected = selection == ChargingEtaSelection.OEM_ONLY,
            onLeft = { onSelected(ChargingEtaSelection.OEM_ONLY) },
            onRight = { onSelected(ChargingEtaSelection.CALCULATED) },
            leftWidth = 170.dp,
            rightWidth = 125.dp,
            animateSelection = true
        )
    }
}

@Composable
private fun TelegramNumberStepper(
    setting: TelegramNumberSetting
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(7.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = setting.label,
            color = LocalBydPalette.current.text,
            fontSize = 13.sp,
            fontWeight = FontWeight.SemiBold,
            modifier = Modifier.weight(1f),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
        ActionButton(
            text = "-",
            onClick = {
                setting.onValueChange((setting.value - setting.step).coerceAtLeast(setting.range.start))
            },
            enabled = setting.value > setting.range.start + 0.0001f,
            modifier = Modifier.width(42.dp)
        )
        NumericInput(
            value = formatTelegramNumber(setting.value, setting.unit),
            modifier = Modifier.width(72.dp)
        )
        ActionButton(
            text = "+",
            onClick = {
                setting.onValueChange((setting.value + setting.step).coerceAtMost(setting.range.endInclusive))
            },
            enabled = setting.value < setting.range.endInclusive - 0.0001f,
            modifier = Modifier.width(42.dp)
        )
    }
}

@Composable
private fun TelegramLocationDialog(
    strings: TelegramStrings,
    enabled: Boolean,
    navigatorMask: Int,
    onApply: (Boolean, Int) -> Unit,
    onDismiss: () -> Unit
) {
    val p = LocalBydPalette.current
    var selectedEnabled by remember(enabled) { mutableStateOf(enabled) }
    var selectedMask by remember(navigatorMask) { mutableStateOf(TelegramNavigatorMask.sanitize(navigatorMask)) }
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false, dismissOnClickOutside = false)
    ) {
        Box(
            modifier = Modifier.fillMaxSize().background(p.background.copy(alpha = 0.82f)).padding(28.dp),
            contentAlignment = Alignment.Center
        ) {
            ModalInputBlocker()
            Column(
                modifier = Modifier.width(520.dp).background(p.panel, Rounded8)
                    .border(1.dp, p.borderStrong, Rounded8).padding(20.dp)
            ) {
                Text(strings.locationSettings, color = p.text, fontSize = 19.sp, fontWeight = FontWeight.SemiBold)
                Spacer(Modifier.height(8.dp))
                SwitchControlRow(SwitchToggle(selectedEnabled, { selectedEnabled = it }), Modifier.fillMaxWidth().height(42.dp)) {
                    Text(strings.locationMaster, color = p.text, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                }
                listOf(
                    TelegramNavigatorMask.GOOGLE to strings.googleNavigator,
                    TelegramNavigatorMask.WAZE to strings.wazeNavigator,
                    TelegramNavigatorMask.APPLE to strings.appleNavigator,
                    TelegramNavigatorMask.OSM to strings.osmNavigator
                ).forEach { (bit, label) ->
                    SwitchControlRow(
                        SwitchToggle((selectedMask and bit) != 0, { checked ->
                            selectedMask = if (checked) selectedMask or bit else selectedMask and bit.inv()
                        }),
                        Modifier.fillMaxWidth().height(42.dp)
                    ) {
                        Text(label, color = p.text, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                    }
                }
                Spacer(Modifier.height(14.dp))
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    ActionButton(strings.locationClose, { onApply(selectedEnabled, TelegramNavigatorMask.sanitize(selectedMask)) }, modifier = Modifier.width(140.dp))
                }
            }
            RuntimeDialogRecoveryShield("telegram-location")
        }
    }
}

private fun formatTelegramNumber(value: Float, unit: String): String {
    return if (unit == "V") "%.1f V".format(Locale.US, value) else {
        val number = value.toInt()
        if (unit == "%") "$number%" else "$number $unit"
    }
}

private fun telegramNumberSetting(
    type: TelegramMessageType,
    config: TelegramConfig,
    strings: TelegramStrings,
    onConfigChanged: (TelegramConfig) -> Unit
): TelegramNumberSetting? = when (type) {
    TelegramMessageType.CHARGING_PROGRESS -> TelegramNumberSetting(
        strings.chargeStep,
        config.chargeStepPercent.toFloat(),
        1f..99f,
        "%"
    ) { onConfigChanged(config.copy(chargeStepPercent = it.toInt())) }
    TelegramMessageType.LOW_12V_VOLTAGE -> TelegramNumberSetting(
        strings.low12vThreshold,
        config.low12vThresholdVolts,
        9f..15f,
        "V",
        step = 0.1f
    ) { onConfigChanged(config.copy(low12vThresholdVolts = (kotlin.math.round(it * 10f) / 10f).coerceIn(9f, 15f))) }
    TelegramMessageType.TELEMETRY_UNAVAILABLE -> TelegramNumberSetting(
        strings.telemetryDelay,
        config.telemetryUnavailableMinutes.toFloat(),
        1f..60f,
        strings.minuteUnit
    ) { onConfigChanged(config.copy(telemetryUnavailableMinutes = it.toInt())) }
    TelegramMessageType.TRIP_SUMMARY -> TelegramNumberSetting(
        strings.tripDelay,
        config.tripSummaryDelaySeconds.toFloat(),
        5f..300f,
        strings.secondUnit,
        step = 5f
    ) { onConfigChanged(config.copy(tripSummaryDelaySeconds = it.toInt())) }
    else -> null
}

internal fun insertTelegramTemplateVariable(value: TextFieldValue, token: String): TextFieldValue {
    val start = minOf(value.selection.start, value.selection.end).coerceIn(0, value.text.length)
    val end = maxOf(value.selection.start, value.selection.end).coerceIn(start, value.text.length)
    val text = value.text.replaceRange(start, end, token)
    return TextFieldValue(text = text, selection = TextRange(start + token.length))
}

@Composable
private fun TelegramVariableDialog(
    strings: UiStrings,
    variables: List<Pair<String, String>>,
    onSelect: (String) -> Unit,
    onDismiss: () -> Unit
) {
    val p = LocalBydPalette.current
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(p.background.copy(alpha = 0.82f))
                .padding(28.dp),
            contentAlignment = Alignment.Center
        ) {
            ModalInputBlocker()
            Column(
                modifier = Modifier
                    .width(560.dp)
                    .background(p.panel, Rounded8)
                    .border(1.dp, p.borderStrong, Rounded8)
                    .padding(20.dp)
            ) {
                Text(
                    strings.telegram.insertVariable,
                    color = p.text,
                    fontSize = 19.sp,
                    fontWeight = FontWeight.SemiBold
                )
                Spacer(Modifier.height(12.dp))
                Column(
                    modifier = Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState())
                ) {
                    variables.forEachIndexed { index, variable ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 48.dp)
                                .clickable { onSelect(variable.first) }
                                .padding(horizontal = 12.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(16.dp)
                        ) {
                            Text(
                                text = variable.first,
                                color = p.accent,
                                fontSize = 13.sp,
                                fontWeight = FontWeight.SemiBold,
                                fontFamily = FontFamily.Monospace,
                                modifier = Modifier.weight(0.45f)
                            )
                            Text(
                                text = variable.second,
                                color = p.text,
                                fontSize = 13.sp,
                                modifier = Modifier.weight(0.55f)
                            )
                        }
                        if (index != variables.lastIndex) {
                            Box(Modifier.fillMaxWidth().height(1.dp).background(p.border))
                        }
                    }
                }
                Spacer(Modifier.height(14.dp))
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    ActionButton(strings.close, onDismiss, modifier = Modifier.width(140.dp))
                }
            }
            RuntimeDialogRecoveryShield("telegram-variable")
        }
    }
}

private fun telegramTestStatusText(status: TelegramTestStatus, strings: TelegramStrings): String = when (status) {
    TelegramTestStatus.NOT_TESTED -> strings.notTested
    TelegramTestStatus.TESTING -> strings.testing
    TelegramTestStatus.SUCCESS -> strings.connected
    TelegramTestStatus.STORAGE_ERROR -> strings.storageError
    TelegramTestStatus.FAILED -> strings.failed
}

private fun telegramTestStatusKind(status: TelegramTestStatus): StatusKind = when (status) {
    TelegramTestStatus.NOT_TESTED, TelegramTestStatus.TESTING -> StatusKind.WAITING
    TelegramTestStatus.SUCCESS -> StatusKind.OK
    TelegramTestStatus.STORAGE_ERROR, TelegramTestStatus.FAILED -> StatusKind.ERROR
}

@Composable
private fun ExtraTab(
    state: DashboardState?,
    strings: UiStrings,
    updateAutoCheckEnabled: Boolean,
    updateHintEnabled: Boolean,
    diagnosticsBusy: Boolean,
    actionUiState: BydCollectorActionUiState,
    actions: BydCollectorActions,
    language: UiLanguage,
    darkTheme: Boolean,
    onUpdateHintSettings: () -> Unit,
    onRequestClearLogs: () -> Unit,
    session: UiSessionState,
    contentReady: Boolean,
) {
    var leftBodyHeight by remember(language) { mutableStateOf(0) }
    var rightBodyHeight by remember(language) { mutableStateOf(0) }
    val optionsCardHeight = maxOf(312.dp,
        with(LocalDensity.current) { maxOf(leftBodyHeight, rightBodyHeight).toDp() } + 70.dp)
    val shareStage by com.bydcollector.collector.diagnostics.DiagnosticLogRecorder.shareStage.collectAsStateWithLifecycle()
    val logsBusy = diagnosticsBusy || shareStage != null
    TabScrollColumn(AppTab.EXTRA, session, contentReady) {
        ScreenTitle(strings.extraTab, strings.extraSubtitle)
        // Measure natural bodies, including multiline text; intrinsics can undercount minLines.
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            SectionCard(strings.keepAlive, Modifier.weight(1f).heightIn(min = optionsCardHeight)) {
                Column(Modifier.fillMaxWidth().onGloballyPositioned { leftBodyHeight = it.size.height }) {
                    SwitchRow(
                        strings.restoreConnectivity,
                        state?.keepWifiEnabled == true,
                        actions::onToggleConnectivityRecovery,
                        divider = false,
                        enabled = !actionUiState.isPending("connectivityRecovery")
                    )
                    Text(strings.restoreConnectivityDescription, color = LocalBydPalette.current.muted,
                        fontSize = 12.sp, lineHeight = 16.sp, modifier = Modifier.padding(bottom = 6.dp))
                    Box(Modifier.fillMaxWidth().height(1.dp).background(LocalBydPalette.current.border))
                    val uk = language == UiLanguage.UK
                    val mode = when {
                        state?.keepApn3Enabled == true -> 2
                        state?.keepMobileDataEnabled == true -> 1
                        else -> 0
                    }
                    Row(Modifier.fillMaxWidth().padding(top = 8.dp).heightIn(min = 42.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text(if (uk) "Відновлювати стільниковий зв’язок" else "Restore cellular connection",
                            color = LocalBydPalette.current.text, fontSize = 14.sp, fontWeight = FontWeight.SemiBold,
                            maxLines = 2, modifier = Modifier.weight(1f).padding(end = 8.dp))
                        CellularModeControl(if (uk) "Вимкнено" else "Off", mode, actions::onCellularRecovery)
                    }
                    Text(
                        if (uk) {
                            "APN2 пробуджує планшет і може збільшити споживання енергії.\n" +
                                "APN3 передає дані без пробудження планшета. Підтримка залежить від прошивки авто."
                        } else {
                            "APN2 wakes the tablet and may increase power consumption.\n" +
                                "APN3 transfers data without waking the tablet. Support depends on the vehicle firmware."
                        }, color = LocalBydPalette.current.muted, fontSize = 12.sp, lineHeight = 16.sp,
                        modifier = Modifier.padding(bottom = if (mode == 0) 6.dp else 0.dp)
                    )
                    if (mode != 0) {
                        val palette = LocalBydPalette.current
                        val status = state?.wakeDiscoveryStatus.orEmpty()
                        val (label, color) = if (mode == 2) when (status) {
                            "apn3_found" -> (if (uk) "Служба APN3 доступна" else "APN3 service available") to palette.green
                            "apn3_failed" -> (if (uk) "Служба APN3 недоступна" else "APN3 service unavailable") to palette.red
                            else -> (if (uk) "Перевірка доступності служби APN3…" else "Checking APN3 service availability…") to palette.yellow
                        } else when (status) {
                            "found" -> strings.wakeDiscoveryFound to palette.green
                            "failed" -> strings.wakeDiscoveryFailed to palette.red
                            else -> strings.wakeDiscoveryPending to palette.muted
                        }
                        Text(label, color = color, fontSize = 12.sp, lineHeight = 16.sp,
                            modifier = Modifier.fillMaxWidth().padding(top = 2.dp, bottom = 6.dp))
                    }
                    Box(Modifier.fillMaxWidth().height(1.dp).background(LocalBydPalette.current.border))
                    val screenOffEnabled = mode == 1
                    Box(Modifier.alpha(if (screenOffEnabled) 1f else 0.62f)) {
                        SwitchRow(
                            strings.screenOffAfterRecovery,
                            state?.screenOffAfterRecoveryEnabled ?: true,
                            { enabled ->
                                if (!actionUiState.isPending("cellularRecovery") &&
                                    !actionUiState.isPending("screenOffAfterRecovery")) {
                                    actions.onToggleScreenOffAfterRecovery(enabled)
                                }
                            },
                            enabled = screenOffEnabled
                        )
                    }
                    SwitchRow(
                        strings.keepBluetooth,
                        state?.keepBluetoothEnabled == true,
                        actions::onToggleKeepBluetooth,
                        enabled = !actionUiState.isPending("bluetoothRecovery")
                    )
                    SwitchRow(
                        strings.restoreCollector,
                        state?.recoverCollectorServiceEnabled == true,
                        actions::onToggleKeepCollector,
                        enabled = !actionUiState.isPending("collectorRecovery")
                    )
                    SwitchRow(
                        strings.restoreUsb,
                        state?.keepUsbEnabled == true,
                        actions::onToggleKeepUsb,
                        divider = false,
                        enabled = !actionUiState.isPending("usbRecovery")
                    )
                    Text(strings.restoreUsbDescription, color = LocalBydPalette.current.muted,
                        fontSize = 12.sp, lineHeight = 16.sp, modifier = Modifier.padding(bottom = 6.dp))
                    Box(Modifier.fillMaxWidth().height(1.dp).background(LocalBydPalette.current.border))
                    Row(Modifier.fillMaxWidth().padding(top = 10.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        ActionButton(
                            strings.startLogcat,
                            actions::onStartLogcat,
                            primary = true,
                            enabled = state?.logRecording != true && !logsBusy &&
                                !actionUiState.isPending("jobSubmit:logStart"),
                            modifier = Modifier.weight(1f)
                        )
                        ActionButton(
                            strings.stopLogcat,
                            actions::onStopLogcat,
                            enabled = state?.logRecording == true && !logsBusy &&
                                !actionUiState.isPending("jobSubmit:logStop"),
                            modifier = Modifier.weight(1f)
                        )
                    }
                }
            }
            SectionCard(strings.appRuntime, Modifier.weight(1f).heightIn(min = optionsCardHeight)) {
                Column(Modifier.fillMaxWidth().onGloballyPositioned { rightBodyHeight = it.size.height },
                    verticalArrangement = Arrangement.spacedBy(12.dp)) {
                TailscaleRuntimeRow(
                    strings,
                    state?.tailscaleActivationEnabled == true,
                    actions::onToggleTailscaleActivation,
                    pending = actionUiState.isPending("tailscale")
                )
                UpdateSettingsRow(
                    strings = strings,
                    updateAutoCheckEnabled = updateAutoCheckEnabled,
                    actionUiState = actionUiState,
                    actions = actions
                )
                Box(Modifier.fillMaxWidth().height(1.dp).background(LocalBydPalette.current.border))
                UpdateHintSettingsRow(
                    strings = strings,
                    language = language,
                    darkTheme = darkTheme,
                    enabled = updateHintEnabled,
                    togglePending = actionUiState.isPending("updateHint"),
                    appearancePending = actionUiState.isPending("updateHintAppearance"),
                    onChange = actions::onToggleUpdateHint,
                    onSettings = onUpdateHintSettings
                )
                ShutdownSettingsRow(
                    strings = strings,
                    actions = actions,
                    pending = actionUiState.isPending("shutdown")
                )
                Box(Modifier.fillMaxWidth().height(1.dp).background(LocalBydPalette.current.border))
                Row(Modifier.fillMaxWidth().padding(top = 10.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    ActionButton(
                        shareStage?.let { strings.shareLogStages[it.ordinal] } ?: strings.shareLogs,
                        actions::onShareLogs,
                        primary = true,
                        enabled = !logsBusy && !actionUiState.isPending("jobSubmit:logShare"),
                        modifier = Modifier.weight(1f)
                    )
                    ActionButton(
                        strings.clearLogs,
                        onRequestClearLogs,
                        enabled = !logsBusy && !actionUiState.isPending("jobSubmit:logClear"),
                        modifier = Modifier.weight(1f)
                    )
                }
                }
            }
        }
    }
}

@Composable
private fun TailscaleRuntimeRow(
    strings: UiStrings,
    enabled: Boolean,
    onChange: (Boolean) -> Unit,
    pending: Boolean
) {
    val p = LocalBydPalette.current
    Column(Modifier.fillMaxWidth()) {
        SwitchControlRow(
            SwitchToggle(enabled, onChange, enabled = !pending),
            modifier = Modifier.fillMaxWidth().heightIn(min = 72.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    text = strings.activateTailscale,
                    color = p.text,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = strings.activateTailscaleDescription,
                    color = p.muted,
                    fontSize = 12.sp,
                    lineHeight = 16.sp,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
        Box(Modifier.fillMaxWidth().height(1.dp).background(p.border))
    }
}

@Composable
private fun UpdateSettingsRow(
    strings: UiStrings,
    updateAutoCheckEnabled: Boolean,
    actionUiState: BydCollectorActionUiState,
    actions: BydCollectorActions
) {
    SwitchControlRow(
        SwitchToggle(updateAutoCheckEnabled, actions::onToggleUpdateAutoCheck,
            enabled = !actionUiState.isPending("updateAutoCheck")),
        modifier = Modifier.fillMaxWidth().heightIn(min = 72.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(
                text = strings.checkUpdates,
                color = LocalBydPalette.current.text,
                fontSize = 13.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                text = strings.checkUpdatesDescription,
                color = LocalBydPalette.current.muted,
                fontSize = 12.sp,
                lineHeight = 16.sp,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
        }
        ActionButton(
            if (actionUiState.isPending("updateReopen")) strings.loading else strings.checkUpdates,
            actions::onCheckForUpdates,
            enabled = !actionUiState.isPending("updateReopen"),
            modifier = Modifier.width(210.dp)
        )
    }
}

@Composable
private fun ShutdownSettingsRow(strings: UiStrings, actions: BydCollectorActions, pending: Boolean) {
    val p = LocalBydPalette.current
    Column(Modifier.fillMaxWidth()) {
        Box(
            Modifier
                .fillMaxWidth()
                .height(1.dp)
                .background(p.border)
        )
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 58.dp)
                .padding(top = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    text = strings.shutdown,
                    color = p.text,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = strings.shutdownDescription,
                    color = p.muted,
                    fontSize = 12.sp,
                    lineHeight = 16.sp,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            }
            if (pending) CircularProgressIndicator(Modifier.size(24.dp), color = p.red, strokeWidth = 2.dp)
            else ShutdownIconButton(onClick = actions::onShutdownApp)
        }
    }
}

@Composable
private fun ShutdownIconButton(onClick: () -> Unit, enabled: Boolean = true) {
    val p = LocalBydPalette.current
    val interactionSource = remember { MutableInteractionSource() }
    val pressed by interactionSource.collectIsPressedAsState()
    val press = rememberForcedPressClick(enabled = enabled, onClick = onClick)
    val visualPressed = pressed || press.visualPressed
    val buttonBackground = if (visualPressed) p.redSoft else p.redSoft.copy(alpha = 0.56f)
    Box(
        modifier = Modifier
            .size(42.dp)
            .pressScaleModifier(interactionSource, forcePressed = press.visualPressed)
            .background(buttonBackground, Rounded8)
            .border(1.dp, p.red.copy(alpha = 0.72f), Rounded8)
            .clickable(enabled = enabled && !press.locked, interactionSource = interactionSource, indication = null) {
                press.onClick()
            },
        contentAlignment = Alignment.Center
    ) {
        ShutdownIcon(color = p.red, modifier = Modifier.size(23.dp))
    }
}

@Composable
private fun UpdateHintSettingsRow(
    strings: UiStrings,
    language: UiLanguage,
    darkTheme: Boolean,
    enabled: Boolean,
    togglePending: Boolean,
    appearancePending: Boolean,
    onChange: (Boolean) -> Unit,
    onSettings: () -> Unit
) {
    val p = LocalBydPalette.current
    SwitchControlRow(
        toggle = SwitchToggle(enabled, onChange, enabled = !togglePending),
        modifier = Modifier.fillMaxWidth().heightIn(min = 72.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(strings.updateHintTitle, color = p.text, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
            Text(strings.updateHintDescription, color = p.muted, fontSize = 12.sp, lineHeight = 16.sp, maxLines = 2)
        }
        if (appearancePending) {
            CircularProgressIndicator(Modifier.size(22.dp), color = p.accent, strokeWidth = 2.dp)
        } else UpdateHintSettingsButton(language, darkTheme, onSettings)
    }
}

@Composable
private fun ArchiveShareIconButton(
    enabled: Boolean,
    loading: Boolean = false,
    contentDescription: String,
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val p = LocalBydPalette.current
    val interactionSource = remember { MutableInteractionSource() }
    val pressed by interactionSource.collectIsPressedAsState()
    val press = rememberForcedPressClick(enabled = enabled, onClick = onClick)
    val visualPressed = pressed || press.visualPressed
    val background = when {
        !enabled -> p.surface
        visualPressed -> p.accent.copy(alpha = 0.72f)
        else -> p.accent.copy(alpha = 0.12f)
    }
    Box(
        modifier = modifier
            .height(42.dp)
            .widthIn(min = 112.dp)
            .padding(horizontal = 10.dp)
            .pressScaleModifier(interactionSource, forcePressed = press.visualPressed)
            .background(background, Rounded8)
            .border(1.dp, if (enabled) p.accent.copy(alpha = 0.85f) else p.borderStrong, Rounded8)
            .clickable(
                enabled = enabled && !press.locked,
                interactionSource = interactionSource,
                indication = null
            ) { press.onClick() },
        contentAlignment = Alignment.Center
    ) {
        if (loading) {
            CircularProgressIndicator(modifier = Modifier.size(18.dp), color = p.accent, strokeWidth = 2.dp)
        } else {
            Row(verticalAlignment = Alignment.CenterVertically) {
                ShareIcon(
                    contentDescription = contentDescription,
                    color = when {
                        !enabled -> p.muted.copy(alpha = 0.62f)
                        visualPressed -> p.accentText
                        else -> p.accent
                    },
                    modifier = Modifier.size(22.dp)
                )
                Spacer(Modifier.width(6.dp))
                Text(label, color = when {
                    !enabled -> p.muted.copy(alpha = 0.62f)
                    visualPressed -> p.accentText
                    else -> p.accent
                }, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
            }
        }
    }
}

@Composable
private fun SwitchRow(
    label: String,
    checked: Boolean,
    onChange: (Boolean) -> Unit,
    divider: Boolean = true,
    enabled: Boolean = true
) {
    val p = LocalBydPalette.current
    Column(Modifier.fillMaxWidth()) {
        SwitchControlRow(SwitchToggle(checked, onChange, enabled = enabled), Modifier.fillMaxWidth().height(42.dp)) {
            Text(label, color = p.text, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
        }
        if (divider) {
            Box(Modifier.fillMaxWidth().height(1.dp).background(p.border))
        }
    }
}

@Composable
private fun ModalInputBlocker() {
    val interactionSource = remember { MutableInteractionSource() }
    Box(
        modifier = Modifier
            .fillMaxSize()
            .clickable(
                interactionSource = interactionSource,
                indication = null,
                onClick = {}
            )
    )
}

@Composable
private fun UpdateCheckDialog(
    strings: UiStrings,
    appVersionName: String,
    language: UiLanguage,
    state: UpdateUiState,
    actionUiState: BydCollectorActionUiState,
    releaseNotesHistory: ReleaseNotesHistory?,
    onPresented: () -> Unit,
    onDismiss: () -> Unit,
    onUpdate: () -> Unit,
    onCancel: () -> Unit
) {
    val p = LocalBydPalette.current
    val releaseNotesScroll = rememberScrollState()
    val primaryOperation = if (state is UpdateUiState.Downloading || state is UpdateUiState.CancelError) {
        "updateCancel"
    } else "updateInstall"
    val primaryPending = actionUiState.isPending(primaryOperation)
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(p.background.copy(alpha = 0.82f))
            .padding(28.dp),
        contentAlignment = Alignment.Center
    ) {
        //guard modal taps from reaching the dashboard behind the dialog
        ModalInputBlocker()
        Column(
            modifier = Modifier
                .widthIn(min = 360.dp, max = 540.dp)
                .height(430.dp)
                .drawWithContent {
                    drawContent()
                    if (state is UpdateUiState.Available) onPresented()
                }
                .background(p.panel, Rounded8)
                .border(1.dp, p.borderStrong, Rounded8)
                .padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Text(strings.updates, color = p.text, fontSize = 19.sp, fontWeight = FontWeight.SemiBold)
            Text("${strings.currentVersion} v$appVersionName", color = p.muted, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .background(p.pathField, Rounded8)
                    .border(1.dp, p.border, Rounded8)
                    .padding(12.dp)
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .verticalScroll(releaseNotesScroll)
                ) {
                    when (state) {
                        UpdateUiState.Checking -> Text(strings.checkingForUpdate, color = p.text, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                        UpdateUiState.UpToDate -> Text(strings.latestVersion, color = p.text, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                        is UpdateUiState.Available -> AvailableUpdateNotes(strings, state.info, language, releaseNotesHistory)
                        is UpdateUiState.Downloading -> {
                            DownloadingUpdateHeader(strings)
                            Spacer(Modifier.height(10.dp))
                            AvailableUpdateNotes(strings, state.info, language, releaseNotesHistory)
                        }
                        is UpdateUiState.Cancelling -> {
                            Text(strings.updateCancelling, color = p.text, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                            Spacer(Modifier.height(10.dp))
                            AvailableUpdateNotes(strings, state.info, language, releaseNotesHistory)
                        }
                        is UpdateUiState.Cancelled -> {
                            Text(strings.updateCancelled, color = p.text, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                            Spacer(Modifier.height(10.dp))
                            AvailableUpdateNotes(strings, state.info, language, releaseNotesHistory)
                        }
                        is UpdateUiState.CancelError -> {
                            Text(strings.updateCancelFailed, color = p.text, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                            Spacer(Modifier.height(10.dp))
                            AvailableUpdateNotes(strings, state.info, language, releaseNotesHistory)
                        }
                        is UpdateUiState.Error -> Text(updateFailureMessage(strings, state.stage, state.message), color = p.text, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                        UpdateUiState.Hidden -> Text(strings.checkingForUpdate, color = p.text, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                    }
                }
            }
            if (state is UpdateUiState.Downloading) {
                UpdateProgressBar(state.progress)
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                ActionButton(
                    text = if (primaryPending) strings.loading
                        else if (state is UpdateUiState.Downloading || state is UpdateUiState.CancelError) strings.cancel
                        else if (state is UpdateUiState.Cancelling) strings.updateCancelling else strings.update,
                    onClick = if (state is UpdateUiState.Downloading || state is UpdateUiState.CancelError) onCancel else onUpdate,
                    primary = true,
                    enabled = !primaryPending && (state is UpdateUiState.Available || state is UpdateUiState.Cancelled ||
                        state is UpdateUiState.Downloading || state is UpdateUiState.CancelError),
                    modifier = Modifier.weight(1f)
                )
                ActionButton(strings.close, onDismiss,
                    enabled = !actionUiState.isPending("updateDismiss"),
                    modifier = Modifier.weight(1f)
                )
            }
        }
    }
}

@Composable
private fun TripsCompressionDialog(
    strings: UiStrings,
    state: TripCompressionState,
    operationPending: Boolean,
    dismissPending: Boolean,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit
) {
    val p = LocalBydPalette.current
    BackHandler(enabled = !state.running && !dismissPending) { onDismiss() }
    Box(
        Modifier.fillMaxSize().background(p.background.copy(alpha = 0.82f)).padding(28.dp),
        contentAlignment = Alignment.Center
    ) {
        ModalInputBlocker()
        Column(
            Modifier.width(560.dp).height(340.dp).background(p.panel, Rounded8)
                .border(1.dp, p.borderStrong, Rounded8).padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Text(strings.tripsCompressionTitle, color = p.text, fontSize = 19.sp, fontWeight = FontWeight.SemiBold)
            Column(
                Modifier.weight(1f).fillMaxWidth().background(p.pathField, Rounded8)
                    .border(1.dp, p.border, Rounded8).padding(12.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                when {
                    state.running -> {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            CircularProgressIndicator(Modifier.size(28.dp), color = p.accent, strokeWidth = 3.dp)
                            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Text("${strings.step} ${state.stepIndex + 1}/${strings.tripsCompressionSteps.size}", color = p.text, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                                Text(strings.tripsCompressionSteps[state.stepIndex.coerceIn(0, strings.tripsCompressionSteps.lastIndex)], color = p.muted, fontSize = 14.sp, lineHeight = 19.sp)
                            }
                        }
                        Text(strings.tripsCompressionWarning, color = p.muted, fontSize = 14.sp, lineHeight = 19.sp)
                    }
                    state.error != null -> {
                        Text(strings.tripsCompressionFailed, color = p.red, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                        Text(operationFailureDetail(strings, state.error), color = p.muted, fontSize = 13.sp, lineHeight = 18.sp)
                    }
                    state.completed -> {
                        Text(strings.tripsCompressionComplete, color = p.green, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                        Text("${UiSizeFormatter.bytes(state.beforeBytes, strings)} → ${UiSizeFormatter.bytes(state.afterBytes, strings)}", color = p.text, fontSize = 15.sp)
                        val saved = (state.beforeBytes - state.afterBytes).coerceAtLeast(0L)
                        Text(
                            if (saved == 0L) strings.tripsCompressionNoSavings
                            else String.format(strings.tripsCompressionSaved, UiSizeFormatter.bytes(saved, strings)),
                            color = p.muted, fontSize = 14.sp, lineHeight = 19.sp
                        )
                    }
                    else -> {
                        Text(strings.tripsCompressionWarning, color = p.text, fontSize = 14.sp, lineHeight = 19.sp)
                        Text(strings.tripsCompressionConfirm, color = p.text, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                    }
                }
            }
            if (!state.running) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    if (state.error != null || state.completed) {
                        ActionButton(strings.ok, onDismiss, enabled = !dismissPending,
                            modifier = Modifier.weight(1f))
                    } else {
                        ActionButton(strings.yes, onConfirm, primary = true, enabled = !operationPending,
                            modifier = Modifier.weight(1f))
                        ActionButton(strings.no, onDismiss, enabled = !dismissPending,
                            modifier = Modifier.weight(1f))
                    }
                }
            }
        }
    }
}

@Composable
private fun DatabaseMaintenanceDialog(
    strings: UiStrings,
    state: DbMaintenanceUiState,
    actionUiState: BydCollectorActionUiState,
    onConfirm: () -> Unit,
    onCancel: () -> Unit,
    onDismiss: () -> Unit
) {
    val p = LocalBydPalette.current
    val archivePending = actionUiState.isPending("archiveStart")
    val cancelPending = actionUiState.isPending("archiveCancel")
    val dismissPending = actionUiState.isPending("archiveDismiss")
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(p.background.copy(alpha = 0.82f))
            .padding(28.dp),
        contentAlignment = Alignment.Center
    ) {
        //guard modal taps from reaching the dashboard behind the dialog
        ModalInputBlocker()
        Column(
            modifier = Modifier
                .width(560.dp)
                .height(if (!state.running && !state.completed && state.error == null) 340.dp else 300.dp)
                .background(p.panel, Rounded8)
                .border(1.dp, p.borderStrong, Rounded8)
                .padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Text(operationTitle(strings, state.operation), color = p.text, fontSize = 19.sp, fontWeight = FontWeight.SemiBold)
            Column(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .background(p.pathField, Rounded8)
                    .border(1.dp, p.border, Rounded8)
                    .padding(12.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                when {
                    state.running -> DatabaseMaintenanceRunningBody(strings, state)
                    state.error != null -> Text("${strings.dbMaintenanceFailed}: ${localizedDbMaintenanceError(strings, state.error)}", color = p.red, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                    state.completed -> {
                        Text(strings.dbMaintenanceComplete, color = p.green, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                        state.warning?.let {
                            Text(archiveCompletionWarning(strings, it), color = p.yellow, fontSize = 14.sp, lineHeight = 19.sp)
                        }
                        state.archivePath?.let {
                            Text("${strings.dbMaintenanceArchivePath} $it", color = p.muted, fontSize = 13.sp, lineHeight = 18.sp)
                        }
                    }
                    else -> DatabaseMaintenanceConfirmBody(strings, state)
                }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                when {
                    state.error != null || state.completed -> {
                        ActionButton(strings.ok, onDismiss, enabled = !dismissPending,
                            modifier = Modifier.weight(1f))
                    }
                    state.running -> {
                        ActionButton(strings.cancel, onCancel,
                            enabled = state.cancelAvailable && !cancelPending, modifier = Modifier.weight(1f))
                    }
                    else -> {
                        ActionButton(strings.yes, onConfirm, primary = true, enabled = !archivePending,
                            modifier = Modifier.weight(1f))
                        ActionButton(strings.no, onDismiss, enabled = !dismissPending,
                            modifier = Modifier.weight(1f))
                    }
                }
            }
        }
    }
}

@Composable
private fun DatabaseMaintenanceConfirmBody(
    strings: UiStrings,
    state: DbMaintenanceUiState
) {
    val p = LocalBydPalette.current
    val preflight = state.mainArchivePreflight
    val pending = (preflight?.mqttPending ?: 0L) +
        (preflight?.influxPending ?: 0L)
    val debugArchive = state.operation == DbMaintenanceOperation.DEBUG_ARCHIVE
    val inspectionWarning = preflight?.warning
    val hasPendingWork = inspectionWarning == null && pending > 0L
    Text(
        if (debugArchive) strings.dbMaintenanceDebugStopWarning else strings.dbMaintenanceStopWarning,
        color = p.text,
        fontSize = 14.sp,
        lineHeight = 19.sp,
        fontWeight = FontWeight.SemiBold
    )
    inspectionWarning?.let {
        Text(archivePreflightWarning(strings), color = p.yellow, fontSize = 14.sp, lineHeight = 19.sp)
    }
    preflight?.telegramStorageWarning?.let {
        Text(String.format(strings.dbMaintenanceTelegramStorageWarningTemplate, operationFailureDetail(strings, it)),
            color = p.yellow, fontSize = 14.sp, lineHeight = 19.sp)
    }
    if (!debugArchive && inspectionWarning == null && pending > 0L) {
        Text(
            String.format(
                strings.dbMaintenancePendingTemplate,
                preflight?.mqttPending ?: 0L,
                preflight?.influxPending ?: 0L
            ),
            color = p.yellow,
            fontSize = 14.sp,
            lineHeight = 19.sp
        )
    }
    if (!debugArchive && hasPendingWork) {
        Text(strings.dbMaintenanceArchivePendingWarning, color = p.yellow, fontSize = 14.sp, lineHeight = 19.sp)
    }
    Text(String.format(strings.dbMaintenanceConfirmTemplate, operationTitle(strings, state.operation)), color = p.text, fontSize = 14.sp, lineHeight = 19.sp, fontWeight = FontWeight.SemiBold)
    Text(strings.operationCannotBeStopped, color = p.text, fontSize = 14.sp, lineHeight = 19.sp)
    Text(strings.interruptionDataLossRisk, color = p.red, fontSize = 15.sp, lineHeight = 20.sp, fontWeight = FontWeight.Bold)
}

@Composable
private fun DatabaseMaintenanceRunningBody(strings: UiStrings, state: DbMaintenanceUiState) {
    val p = LocalBydPalette.current
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        CircularProgressIndicator(modifier = Modifier.size(28.dp), color = p.accent, strokeWidth = 3.dp)
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("${strings.step} ${state.stepIndex}/${state.stepCount}", color = p.text, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
            Text(localizedMaintenanceMessage(strings, state), color = p.muted, fontSize = 14.sp, lineHeight = 19.sp)
        }
    }
}

private fun localizedMaintenanceMessage(strings: UiStrings, state: DbMaintenanceUiState): String {
    return if (strings.step == "Крок") state.messageUk.ifBlank { state.operation.stepsUk.getOrNull((state.stepIndex - 1).coerceAtLeast(0)) ?: "" }
    else state.messageEn.ifBlank { state.operation.stepsEn.getOrNull((state.stepIndex - 1).coerceAtLeast(0)) ?: "" }
}

@Composable
private fun ArchiveDeleteDialog(
    strings: UiStrings,
    count: Int,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit
) {
    val p = LocalBydPalette.current
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(p.background.copy(alpha = 0.82f))
            .padding(28.dp),
        contentAlignment = Alignment.Center
    ) {
        ModalInputBlocker()
        Column(
            modifier = Modifier
                .width(440.dp)
                .background(p.panel, Rounded8)
                .border(1.dp, p.borderStrong, Rounded8)
                .padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Text(strings.deleteSelected, color = p.text, fontSize = 19.sp, fontWeight = FontWeight.SemiBold)
            Text(String.format(strings.selectedArchivesTemplate, count), color = p.muted, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
            Text(strings.deleteArchivesQuestion, color = p.text, fontSize = 14.sp, lineHeight = 19.sp, fontWeight = FontWeight.SemiBold)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                ActionButton(strings.yes, onConfirm, primary = true, modifier = Modifier.weight(1f))
                ActionButton(strings.no, onDismiss, modifier = Modifier.weight(1f))
            }
        }
    }
}

@Composable
private fun ArchiveStorageProgressDialog(strings: UiStrings, status: ArchiveStorageJobStatus) {
    val p = LocalBydPalette.current
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(p.background.copy(alpha = 0.82f))
            .padding(28.dp),
        contentAlignment = Alignment.Center
    ) {
        ModalInputBlocker()
        Column(
            modifier = Modifier
                .width(440.dp)
                .background(p.panel, Rounded8)
                .border(1.dp, p.borderStrong, Rounded8)
                .padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Text(strings.deleteSelected, color = p.text, fontSize = 19.sp, fontWeight = FontWeight.SemiBold)
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                CircularProgressIndicator(modifier = Modifier.size(28.dp), color = p.accent, strokeWidth = 3.dp)
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("${strings.step} ${status.stepIndex}/${status.stepCount}", color = p.text, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                    Text(localizedArchiveStorageMessage(strings, status), color = p.muted, fontSize = 14.sp, lineHeight = 19.sp)
                }
            }
        }
    }
}

@Composable
private fun StorageTab(
    state: DashboardState?,
    strings: UiStrings,
    actions: BydCollectorActions,
    actionUiState: BydCollectorActionUiState,
    onRequestDelete: (List<String>) -> Unit,
    session: UiSessionState,
    contentReady: Boolean
) {
    val snapshot = state?.archiveStorageSnapshot
    val entries = snapshot?.let {
        projectArchiveStorageRows(
            it,
            state?.archiveStorageItemStates.orEmpty(),
            state?.archiveStorageScanPending == true,
            state?.archiveStorageItemStatesAvailable == true
        )
    }.orEmpty()
    val listKey = entries.map { it.key }.sorted()
    var selectedIds by remember(actionUiState.archiveShareHandoffGeneration) {
        mutableStateOf(emptySet<String>())
    }
    LaunchedEffect(listKey) { selectedIds = selectedIds.intersect(listKey.toSet()) }
    val limitGb = state?.archiveStorageLimitGb ?: 2
    var draftLimitGb by remember(limitGb) { mutableStateOf(limitGb) }
    var newestFirst by remember { mutableStateOf(true) }
    val sortedEntries = if (newestFirst) {
        entries.sortedWith(compareByDescending<ArchiveStorageRow> { it.sortTimestampMs }.thenBy { it.key })
    } else {
        entries.sortedWith(compareBy<ArchiveStorageRow> { it.sortTimestampMs }.thenBy { it.key })
    }
    val job = state?.archiveStorageJobStatus
    val selectedEntries = sortedEntries.filter { it.key in selectedIds }
    val selectedArchiveIds = selectedEntries.mapNotNull { it.shareEntryId }
    val selectedDeleteIds = selectedEntries.flatMap { it.deleteEntryIds }
    val shareEnabled = selectedIds.isNotEmpty() &&
        selectedEntries.size == selectedIds.size &&
        selectedArchiveIds.size == selectedIds.size &&
        job?.running != true &&
        !CollectorService.isArchiveStorageActive()
    val topCardHeight = 156.dp

    TabScrollColumn(AppTab.STORAGE, session, contentReady) {
        ScreenTitle(strings.storageTab, strings.storageSubtitle)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                SectionCard(strings.activeDatabase, modifier = Modifier.weight(0.6f).height(topCardHeight)) {
                    Row(
                        Modifier.fillMaxWidth().height(34.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            strings.size,
                            color = LocalBydPalette.current.text,
                            fontSize = 14.sp,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.weight(1f),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            String.format(
                                strings.activeDatabaseSizeTemplate,
                                UiSizeFormatter.bytes(snapshot?.activeDatabaseSizeBytes ?: 0L, strings),
                                UiSizeFormatter.bytes(snapshot?.mainDatabaseSizeBytes ?: state?.databaseSizeBytes ?: 0L, strings),
                                UiSizeFormatter.bytes(snapshot?.debugDatabaseSizeBytes ?: state?.debugDatabaseSizeBytes ?: 0L, strings),
                                UiSizeFormatter.bytes(snapshot?.tripsDatabaseSizeBytes ?: 0L, strings)
                            ),
                            color = LocalBydPalette.current.text,
                            fontSize = 14.sp,
                            fontWeight = FontWeight.SemiBold,
                            textAlign = TextAlign.End,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    state?.mainStorageCutoverDeferredReason?.let {
                        Text(
                            strings.mainStorageCutoverDeferred,
                            color = LocalBydPalette.current.yellow,
                            fontSize = 12.sp,
                            lineHeight = 15.sp,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    state?.mainStorageCutoverError?.let { error ->
                        Text(
                            String.format(strings.mainStorageCutoverErrorTemplate, error),
                            color = LocalBydPalette.current.red,
                            fontSize = 12.sp,
                            lineHeight = 15.sp,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    state?.debugStorageCutoverError?.let { error ->
                        Text(
                            String.format(strings.debugStorageCutoverErrorTemplate, error),
                            color = LocalBydPalette.current.red,
                            fontSize = 12.sp,
                            lineHeight = 15.sp,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
                SectionCard(strings.archiveStorageLimit, modifier = Modifier.weight(0.4f).height(topCardHeight)) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                        ActionButton("-", { draftLimitGb = (draftLimitGb - 1).coerceAtLeast(1) }, enabled = draftLimitGb > 1, modifier = Modifier.width(42.dp))
                        ReadOnlyPathField(UiSizeFormatter.gigabytes(draftLimitGb, strings), modifier = Modifier.weight(0.7f))
                        ActionButton("+", { draftLimitGb = (draftLimitGb + 1).coerceAtMost(10) }, enabled = draftLimitGb < 10, modifier = Modifier.width(42.dp))
                        ActionButton(strings.ok, { actions.onSetArchiveStorageLimitGb(draftLimitGb) }, primary = true,
                            enabled = draftLimitGb != limitGb && !actionUiState.isPending("archiveLimit"),
                            modifier = Modifier.weight(1f))
                    }
                    Text(strings.archiveStorageLimitHint, color = LocalBydPalette.current.muted, fontSize = 12.sp, lineHeight = 16.sp)
                }
        }
        SectionCard(
                strings.archiveStorage,
                modifier = Modifier.fillMaxWidth(),
                trailing = {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        if (state?.archiveStorageScanPending == true) {
                            StatusPill(strings.archiveCalculating, StatusKind.WAITING, compact = true)
                        }
                        StatusPill(archiveUsageText(snapshot, strings), archiveUsageKind(snapshot), compact = true)
                        if ((snapshot?.processingBytes ?: 0L) > 0L) {
                            StatusPill(
                                (if (strings.step == "Крок") "В обробці: " else "In progress: ") +
                                    UiSizeFormatter.bytes(snapshot!!.processingBytes, strings),
                                StatusKind.WAITING, compact = true
                            )
                        }
                        Text(
                            String.format(strings.archiveCountShortTemplate, entries.size),
                            color = LocalBydPalette.current.muted,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                }
            ) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                    ReadOnlyPathField(snapshot?.archiveRootPath ?: "-", modifier = Modifier.weight(0.6f))
                    ArchiveShareIconButton(
                        enabled = shareEnabled && !actionUiState.archiveShare &&
                            !actionUiState.isPending("jobSubmit:archiveShare"),
                        loading = actionUiState.archiveShare || actionUiState.isPending("jobSubmit:archiveShare"),
                        contentDescription = strings.shareSelectedArchives,
                        label = strings.shareArchives,
                        onClick = { actions.onShareArchives(selectedArchiveIds) },
                        modifier = Modifier.weight(0.4f)
                    )
                    val sortLabel = if (newestFirst) strings.archiveSortNewestFirst else strings.archiveSortOldestFirst
                    ActionButton(sortLabel, { newestFirst = !newestFirst }, modifier = Modifier.width(180.dp))
                }
                job?.takeIf { it.running }?.let {
                    ArchiveStorageInlineStatus(strings, it)
                }
                job?.takeIf { !it.running && it.error != null }?.let {
                    ArchiveStorageInlineStatus(strings, it)
                }
                state?.archiveStorageScanError?.let { error ->
                    Text(
                        (if (strings.step == "Крок") "Не вдалося прочитати архіви: " else "Could not read archives: ") + operationFailureDetail(strings, error),
                        color = LocalBydPalette.current.red, fontSize = 14.sp, lineHeight = 19.sp
                    )
                }
                state?.archiveStorageItemStateError?.let { error ->
                    Text(
                        (if (strings.step == "Крок") "Не вдалося прочитати стан архівів: " else "Could not read archive state: ") + operationFailureDetail(strings, error),
                        color = LocalBydPalette.current.red, fontSize = 14.sp, lineHeight = 19.sp
                    )
                }
                if (entries.isEmpty() && state?.archiveStorageScanError == null && state?.archiveStorageItemStateError == null) {
                    Text(
                        if (state?.archiveStorageScanPending == true) strings.archiveStorageScanning else strings.archiveStorageEmpty,
                        color = LocalBydPalette.current.muted,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                } else if (entries.isNotEmpty()) {
                    sortedEntries.forEach { entry ->
                        key(entry.key) {
                            ArchiveEntryRow(
                                entry = entry,
                                strings = strings,
                                selected = selectedIds.contains(entry.key),
                                onToggle = {
                                    selectedIds = if (selectedIds.contains(entry.key)) {
                                        selectedIds - entry.key
                                    } else {
                                        selectedIds + entry.key
                                    }
                                }
                            )
                        }
                    }
                    Spacer(Modifier.height(6.dp))
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                        ActionButton(if (actionUiState.archiveDeleteDispatch) strings.loading else strings.deleteSelected,
                            { onRequestDelete(selectedDeleteIds) },
                            primary = true,
                            enabled = selectedDeleteIds.isNotEmpty() &&
                                !actionUiState.archiveDeleteDispatch &&
                                !actionUiState.isPending("archiveDelete") &&
                                job?.running != true &&
                                !CollectorService.isArchiveStorageActive(),
                            modifier = Modifier.width(320.dp)
                        )
                    }
                }
        }
    }
}

@Composable
private fun ArchiveStorageInlineStatus(strings: UiStrings, status: ArchiveStorageJobStatus) {
    val p = LocalBydPalette.current
    val progress = status.stepCount.takeIf { it > 0 }
        ?.let { "${status.stepIndex} / $it · " }
        .orEmpty()
    Row(Modifier.fillMaxWidth().height(42.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        if (status.running) {
            CircularProgressIndicator(modifier = Modifier.size(24.dp), color = p.accent, strokeWidth = 3.dp)
        } else {
            StatusPill(strings.error, StatusKind.ERROR, compact = true)
        }
        Text(
            text = progress + (status.error?.let { "${localizedArchiveStorageMessage(strings, status)}: ${operationFailureDetail(strings, it)}" }
                ?: localizedArchiveStorageMessage(strings, status)),
            color = if (status.error != null) p.red else p.muted,
            fontSize = 14.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f)
        )
        status.itemId?.let {
            Text(it, color = p.pathText, fontSize = 13.sp, fontFamily = FontFamily.Monospace, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
        }
    }
}

@Composable
private fun ArchiveEntryRow(
    entry: ArchiveStorageRow,
    strings: UiStrings,
    selected: Boolean,
    onToggle: () -> Unit
) {
    val p = LocalBydPalette.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Box(
            modifier = Modifier
                .size(32.dp)
                .background(if (selected) p.active else p.surface, Rounded8)
                .border(1.dp, if (selected) p.accent else p.borderStrong, Rounded8)
                .clickable(enabled = entry.deleteEntryIds.isNotEmpty(), onClick = onToggle),
            contentAlignment = Alignment.Center
        ) {
            if (selected) Text("✓", color = p.text, fontSize = 15.sp, fontWeight = FontWeight.Bold)
        }
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(entry.displayName, color = p.text, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
            entry.itemState?.let { item ->
                Row(horizontalArrangement = Arrangement.spacedBy(5.dp), verticalAlignment = Alignment.CenterVertically) {
                    if (item.phase.inProgress && item.phase != ArchiveStorageItemPhase.QUEUED) {
                        CircularProgressIndicator(modifier = Modifier.size(12.dp), color = p.accent, strokeWidth = 2.dp)
                    }
                    Text(
                        archiveItemProgressLabel(item, strings),
                        color = when (item.phase) {
                            ArchiveStorageItemPhase.QUEUED -> p.yellow
                            ArchiveStorageItemPhase.READY -> p.green
                            ArchiveStorageItemPhase.FAILED -> p.red
                            else -> p.accent
                        },
                        fontSize = 12.sp, lineHeight = 16.sp
                    )
                }
            }
        }
        Text(if (entry.entries.isEmpty()) "—" else UiSizeFormatter.bytes(entry.sizeBytes, strings),
            color = p.text, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
        val format = when {
            entry.entries.any { it.status == ArchiveEntryStatus.TMP } -> ArchiveEntryStatus.TMP
            entry.entries.any { it.status == ArchiveEntryStatus.RAW_DIRECTORY } -> ArchiveEntryStatus.RAW_DIRECTORY
            entry.entries.any { it.status == ArchiveEntryStatus.COMPRESSED_ZIP } -> ArchiveEntryStatus.COMPRESSED_ZIP
            else -> null
        }
        format?.let { StatusPill(archiveStatusLabel(strings, it), archiveStatusKind(it), compact = true) }
    }
    Box(Modifier.fillMaxWidth().height(1.dp).background(p.border))
}

private fun archiveUsageText(snapshot: ArchiveStorageSnapshot?, strings: UiStrings): String {
    val archiveBytes = snapshot?.archiveBytes ?: 0L
    val limitBytes = snapshot?.archiveLimitBytes ?: 0L
    return "${UiSizeFormatter.bytes(archiveBytes, strings)}/${UiSizeFormatter.bytes(limitBytes, strings)}"
}

private fun archiveUsageKind(snapshot: ArchiveStorageSnapshot?): StatusKind {
    val limitBytes = snapshot?.archiveLimitBytes ?: 0L
    val ratio = if (limitBytes <= 0L) 0.0 else (snapshot?.archiveBytes ?: 0L).toDouble() / limitBytes.toDouble()
    return when {
        ratio <= 0.5 -> StatusKind.OK
        ratio <= 0.9 -> StatusKind.WARNING
        else -> StatusKind.ERROR
    }
}

private fun localizedDbMaintenanceError(strings: UiStrings, error: String): String {
    val normalized = error.lowercase()
    return when {
        "interrupted before completion" in normalized -> strings.dbMaintenanceInterrupted
        "already running" in normalized -> strings.dbMaintenanceAlreadyRunning
        "cancelled" in normalized -> strings.dbMaintenanceCancelled
        else -> strings.dbMaintenanceGenericError
    }
}

private fun operationTitle(strings: UiStrings, operation: DbMaintenanceOperation): String {
    return when (operation) {
        DbMaintenanceOperation.ARCHIVE -> strings.archiveDatabase
        DbMaintenanceOperation.DEBUG_ARCHIVE -> strings.archiveDebugDatabase
    }
}

private fun archiveStatusLabel(strings: UiStrings, status: ArchiveEntryStatus): String {
    return when (status) {
        ArchiveEntryStatus.RAW_DIRECTORY -> strings.archiveStatusRaw
        ArchiveEntryStatus.COMPRESSED_ZIP -> strings.archiveStatusZip
        ArchiveEntryStatus.TMP -> strings.archiveStatusTmp
    }
}

private fun archiveStatusKind(status: ArchiveEntryStatus): StatusKind {
    return when (status) {
        ArchiveEntryStatus.RAW_DIRECTORY -> StatusKind.WARNING
        ArchiveEntryStatus.COMPRESSED_ZIP -> StatusKind.OK
        ArchiveEntryStatus.TMP -> StatusKind.WAITING
    }
}

private fun localizedArchiveStorageMessage(strings: UiStrings, status: ArchiveStorageJobStatus): String {
    val fallback = when (status.mode) {
        ArchiveStorageJobMode.DELETE -> strings.deletingArchive
        ArchiveStorageJobMode.COMPRESS -> strings.archiveDatabase
        ArchiveStorageJobMode.RETENTION -> strings.archiveStorage
        null -> strings.archiveStorage
    }
    return if (strings.step == "Крок") status.messageUk.ifBlank { fallback } else status.messageEn.ifBlank { fallback }
}

@Composable
private fun AvailableUpdateNotes(strings: UiStrings, info: UpdateInfo, language: UiLanguage, history: ReleaseNotesHistory?) {
    val p = LocalBydPalette.current
    val ukrainian = language == UiLanguage.UK
    Text(
        text = "${strings.availableVersion} ${info.version}",
        color = LocalBydPalette.current.text,
        fontSize = 15.sp,
        fontWeight = FontWeight.SemiBold
    )
    Spacer(Modifier.height(12.dp))
    if (history == null || history.loading) {
        Text(if (ukrainian) "Завантажуємо історію змін..." else "Loading release history...", color = p.muted, fontSize = 13.sp)
        Spacer(Modifier.height(12.dp))
    } else if (history.incomplete) {
        Text(
            if (ukrainian) "Історію змін завантажено не повністю. Повторіть перевірку оновлень, щоб спробувати ще раз."
            else "Release history is incomplete. Check for updates again to retry.",
            color = p.yellow, fontSize = 13.sp
        )
        Spacer(Modifier.height(12.dp))
    }
    val entries = history?.entries ?: listOf(ReleaseNotesEntry(info.version, info.releaseNotes))
    entries.forEachIndexed { index, entry ->
        key(entry.version) {
            if (index > 0) {
                Spacer(Modifier.height(12.dp))
                Box(Modifier.fillMaxWidth().height(1.dp).background(p.border))
                Spacer(Modifier.height(12.dp))
            }
            Text("v${entry.version.removePrefix("v")}", color = p.text, fontSize = 14.sp, fontWeight = FontWeight.Bold)
            Spacer(Modifier.height(12.dp))
            val notes = remember(entry, ukrainian) { ReleaseNotesSelector.forVersion(entry, ukrainian) }
            MarkdownPatchNotesText(notes.ifBlank { if (ukrainian) "Опис змін відсутній." else "No release notes provided." })
        }
    }
}

private fun archiveItemProgressLabel(item: ArchiveStorageItemState, strings: UiStrings): String {
    val ukrainian = strings.step == "Крок"
    val phase = when (item.phase) {
        ArchiveStorageItemPhase.QUEUED -> if (ukrainian) "У черзі" else "Queued"
        ArchiveStorageItemPhase.VERIFYING_DATABASE -> if (ukrainian) "Перевіряємо базу..." else "Verifying database..."
        ArchiveStorageItemPhase.CREATING_ZIP -> if (ukrainian) "Створюємо ZIP..." else "Creating ZIP..."
        ArchiveStorageItemPhase.VERIFYING_ZIP -> if (ukrainian) "Перевіряємо ZIP..." else "Verifying ZIP..."
        ArchiveStorageItemPhase.FINALIZING -> if (ukrainian) "Завершуємо..." else "Finalizing..."
        ArchiveStorageItemPhase.READY -> if (ukrainian) "Готовий" else "Ready"
        ArchiveStorageItemPhase.FAILED -> if (ukrainian) "Помилка архівації" else "Archive failed"
        ArchiveStorageItemPhase.DELETING -> if (ukrainian) "Видаляємо..." else "Deleting..."
        ArchiveStorageItemPhase.DELETED -> if (ukrainian) "Видалено" else "Deleted"
        ArchiveStorageItemPhase.RETENTION -> if (ukrainian) "Очищення за лімітом..." else "Applying retention..."
    }
    val step = if (item.stepCount > 0) "${item.stepIndex} / ${item.stepCount} · " else ""
    return step + phase + item.error?.let { ": ${operationFailureDetail(strings, it)}" }.orEmpty()
}

@Composable
private fun ClearLogsDialog(
    strings: UiStrings,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    val p = LocalBydPalette.current
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(p.background.copy(alpha = 0.82f)),
        contentAlignment = Alignment.Center,
    ) {
        ModalInputBlocker()
        Column(
            modifier = Modifier
                .width(520.dp)
                .background(p.panel, Rounded8)
                .border(1.dp, p.borderStrong, Rounded8)
                .padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Text(strings.clearLogsTitle, color = p.text, fontSize = 19.sp, fontWeight = FontWeight.SemiBold)
            Text(strings.clearLogsScope, color = p.text, fontSize = 14.sp, lineHeight = 19.sp, fontWeight = FontWeight.SemiBold)
            Text(strings.clearLogsIrreversible, color = p.red, fontSize = 14.sp, lineHeight = 19.sp, fontWeight = FontWeight.SemiBold)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                ActionButton(strings.clearLogsConfirm, onConfirm, primary = true, modifier = Modifier.weight(1f))
                ActionButton(strings.cancel, onDismiss, modifier = Modifier.weight(1f))
            }
        }
    }
}

@Composable
private fun DownloadingUpdateHeader(strings: UiStrings) {
    Text(
        text = strings.downloadingUpdate,
        color = LocalBydPalette.current.text,
        fontSize = 15.sp,
        fontWeight = FontWeight.SemiBold
    )
}

@Composable
private fun UpdateProgressBar(progress: Int) {
    val p = LocalBydPalette.current
    val percent = progress.coerceIn(0, 100)
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(22.dp)
            .background(p.disabled, Rounded8),
        contentAlignment = Alignment.Center
    ) {
        Box(
            modifier = Modifier
                .fillMaxHeight()
                .fillMaxWidth((percent / 100f).coerceIn(0.02f, 1f))
                .background(p.accent, Rounded8)
                .align(Alignment.CenterStart)
        )
        Text("$percent%", color = p.text, fontSize = 12.sp, fontWeight = FontWeight.Bold)
    }
}

@Composable
private fun MarkdownPatchNotesText(text: String) {
    val p = LocalBydPalette.current
    val blocks = remember(text) { ReleaseNotesMarkdown.parse(text) }
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        blocks.forEach { block ->
            when (block) {
                ReleaseNotesMarkdownBlock.Blank -> Spacer(Modifier.height(6.dp))
                ReleaseNotesMarkdownBlock.Separator -> Box(Modifier.fillMaxWidth().height(1.dp).background(p.border))
                is ReleaseNotesMarkdownBlock.Heading -> Text(
                    text = block.spans.toAnnotatedString(),
                    color = p.text,
                    fontSize = when (block.level) {
                        1 -> 16.sp
                        2 -> 14.sp
                        else -> 13.sp
                    },
                    fontWeight = FontWeight.Bold,
                    lineHeight = 19.sp
                )
                is ReleaseNotesMarkdownBlock.Bullet -> MarkdownListRow("•", block.spans)
                is ReleaseNotesMarkdownBlock.Ordered -> MarkdownListRow("${block.number}.", block.spans)
                is ReleaseNotesMarkdownBlock.Paragraph -> Text(
                    text = block.spans.toAnnotatedString(),
                    color = p.text,
                    fontSize = 13.sp,
                    lineHeight = 18.sp
                )
            }
        }
    }
}

@Composable
private fun MarkdownListRow(marker: String, spans: List<ReleaseNotesMarkdownSpan>) {
    val p = LocalBydPalette.current
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.Top
    ) {
        Text(
            text = marker,
            modifier = Modifier.widthIn(min = 22.dp),
            color = p.text,
            fontSize = 13.sp,
            lineHeight = 18.sp,
            textAlign = TextAlign.End
        )
        Spacer(Modifier.width(6.dp))
        Text(
            text = spans.toAnnotatedString(),
            modifier = Modifier.weight(1f),
            color = p.text,
            fontSize = 13.sp,
            lineHeight = 18.sp
        )
    }
}

@Composable
private fun List<ReleaseNotesMarkdownSpan>.toAnnotatedString(): AnnotatedString {
    val p = LocalBydPalette.current
    return buildAnnotatedString {
        forEach { span ->
            when (span) {
                is ReleaseNotesMarkdownSpan.Text -> append(span.value)
                is ReleaseNotesMarkdownSpan.Bold -> withStyle(SpanStyle(fontWeight = FontWeight.Bold)) { append(span.value) }
                is ReleaseNotesMarkdownSpan.Code -> withStyle(
                    SpanStyle(
                        fontFamily = FontFamily.Monospace,
                        background = p.disabled.copy(alpha = 0.72f)
                    )
                ) {
                    append(span.value)
                }
            }
        }
    }
}

@Composable
private fun BottomTabs(activeTab: AppTab, strings: UiStrings, actions: BydCollectorActions?) {
    val tabs = listOf(
        AppTab.MAIN to (strings.mainTab to BottomTabIcon.HOME),
        AppTab.ALL_PARAMETERS to (strings.allTab to BottomTabIcon.STORAGE),
        AppTab.TRIPS to (strings.tripsTab to BottomTabIcon.TRIPS),
        AppTab.HA to (strings.haTab to BottomTabIcon.HA),
        AppTab.TELEGRAM to (strings.telegram.tab to BottomTabIcon.TELEGRAM),
        AppTab.STORAGE to (strings.storageTab to BottomTabIcon.DATABASE),
        AppTab.EXTRA to (strings.extraTab to BottomTabIcon.GEAR)
    )
    val p = LocalBydPalette.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(58.dp)
            .background(p.surface, Rounded8)
            .padding(7.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        tabs.forEach { (tab, pair) ->
            val selected = tab == activeTab
            val interactionSource = remember { MutableInteractionSource() }
            val press = rememberForcedPressClick(
                enabled = actions != null
            ) { actions?.onTabSelected(tab) }
            Row(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight()
                    .pressScaleModifier(interactionSource, forcePressed = press.visualPressed)
                    .background(if (selected) p.active else p.surface, Rounded8)
                    .clickableNoRipple(interactionSource, press.visualPressed, enabled = actions != null && !press.locked) { press.onClick() }
                    .borderSafe(if (selected) p.accent else p.surface)
                    .padding(horizontal = 10.dp),
                horizontalArrangement = Arrangement.Center,
                verticalAlignment = Alignment.CenterVertically
            ) {
                TabIcon(pair.second, color = if (selected) p.text else p.muted, modifier = Modifier.size(20.dp))
                Spacer(Modifier.width(8.dp))
                Text(
                    text = pair.first,
                    color = if (selected) p.text else p.muted,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}

private fun Modifier.clickableNoRipple(
    interactionSource: MutableInteractionSource,
    forcePressed: Boolean = false,
    enabled: Boolean = true,
    onClick: () -> Unit
): Modifier =
    this.then(
        Modifier.clickable(
            enabled = enabled,
            interactionSource = interactionSource,
            indication = null,
            onClick = onClick
        )
    )

@Composable
private fun Modifier.borderSafe(color: androidx.compose.ui.graphics.Color): Modifier =
    this.then(Modifier.border(1.dp, color, Rounded8))

internal fun formatCount(value: Long): String {
    return if (value < 0L) "-" else "%,d".format(Locale.US, value).replace(",", " ")
}

private fun errorCount(state: DashboardState?): String {
    return if (state?.lastErrorAt != null || state?.lastError != null) "1" else "0"
}

@Composable
private fun TelegramCommandCard(strings: UiStrings, language: UiLanguage, command: TelegramCommand,
    config: TelegramConfig, onConfigChanged: (TelegramConfig) -> Unit, modifier: Modifier = Modifier) {
    val lang = if (language == UiLanguage.UK) TelegramTemplateLanguage.UK else TelegramTemplateLanguage.EN
    val uk = language == UiLanguage.UK
    val saved = config.commands.getValue(command)
    val spec = TelegramCommands.spec(command, lang)
    val default = if (command == TelegramCommand.HELP) config.commands.filterValues { it.enabled }.entries.joinToString("\n") {
        "/${it.value.name} — ${it.key.title(lang)}"
    }.ifBlank { if (uk) "Команди вимкнено" else "Commands disabled" } else spec.defaultTemplate
    val shown = TelegramCommands.templateOverride(command, saved.template) ?: default
    var name by rememberSaveable(command.name) { mutableStateOf("/" + saved.name) }
    var template by rememberSaveable(command.name, stateSaver = TextFieldValue.Saver) { mutableStateOf(TextFieldValue(shown)) }
    var picker by remember { mutableStateOf(false) }
    var previousShown by rememberSaveable(command.name) { mutableStateOf(shown) }
    LaunchedEffect(shown) {
        if ((template.text == previousShown || TelegramCommands.templateOverride(command, template.text) == null) &&
            template.text != shown) template = TextFieldValue(shown)
        previousShown = shown
    }
    fun update(value: TelegramCommandConfig) { onConfigChanged(config.copy(commands = config.commands + (command to value))) }
    val cleanName = name.removePrefix("/")
    val validName = TelegramCommands.validate(config.commands + (command to saved.copy(name = cleanName)))
    val errors = TelegramTemplateRenderer.validate(template.text, spec.allowedVariables)
    SectionCard(title = command.title(lang), modifier = modifier,
        headerToggle = SwitchToggle(saved.enabled, { update(saved.copy(enabled = it)) })) {
        TextInput(if (uk) "Команда" else "Command", name, {
            name = it
            val clean = it.removePrefix("/")
            if (TelegramCommands.validate(config.commands + (command to saved.copy(name = clean)))) update(saved.copy(name = clean))
        }, Modifier.fillMaxWidth())
        if (!validName) Text(if (uk) "1–32: a–z, 0–9, _. Назва має бути унікальною." else "1–32: a–z, 0–9, _. Names must be unique.",
            color = LocalBydPalette.current.red, fontSize = 12.sp)
        TelegramTemplateActions(
            strings = strings,
            title = command.title(lang),
            changed = template.text != default,
            onReset = {
                template = TextFieldValue(default)
                previousShown = default
                update(saved.copy(template = null))
            },
            onPick = if (spec.allowedVariables.isEmpty()) null else ({ picker = true })
        )
        TextValueInput("", template, { next ->
            template = next
            if (TelegramTemplateRenderer.validate(next.text, spec.allowedVariables).isEmpty()) update(saved.copy(template = next.text.takeUnless { it == default }))
        }, Modifier.fillMaxWidth(), multiline = true)
        if (errors.isNotEmpty() && template.text.isNotBlank()) Text(
            if (uk) "Перевірте змінні та обмеження 4 096 символів." else "Check variables and the 4,096-character limit.",
            color = LocalBydPalette.current.red, fontSize = 12.sp)
    }
    if (picker) TelegramVariableDialog(strings, TelegramCommands.pickerVariables(command, spec).map { variable ->
        "{$variable}" to (strings.telegram.variableDescriptions[variable] ?: TelegramCommands.variableDescription(variable, lang))
    }, onSelect = { variable ->
        val next = insertTelegramTemplateVariable(template, variable)
        template = next
        if (TelegramTemplateRenderer.validate(next.text, spec.allowedVariables).isEmpty()) update(saved.copy(template = next.text))
        picker = false
    }, onDismiss = { picker = false })
}
