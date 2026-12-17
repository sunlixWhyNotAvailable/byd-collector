package com.bydcollector.collector.service

import android.content.Context
import android.content.SharedPreferences
import android.os.Bundle
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.math.BigDecimal
import com.bydcollector.collector.update.UpdateHintAppearance
import com.bydcollector.collector.data.local.TelemetryStore
import com.bydcollector.collector.data.normalized.AuxVoltageSource
import com.bydcollector.collector.data.polling.LivePollSource
import com.bydcollector.collector.telegram.TelegramBuiltInTemplates
import com.bydcollector.collector.telegram.ChargingEtaSelection
import com.bydcollector.collector.telegram.TelegramEventType
import com.bydcollector.collector.telegram.TelegramNavigatorMask
import com.bydcollector.collector.telegram.TelegramPayloadLimitState
import com.bydcollector.collector.telegram.TelegramTemplateLanguage
import com.bydcollector.collector.ha.HaIntegrationCategories
import com.bydcollector.collector.ha.HaRunSession
import com.bydcollector.collector.ha.HaExportChannel
import com.bydcollector.collector.influx.InfluxConfig
import com.bydcollector.collector.keepalive.KeepAliveConfig
import com.bydcollector.collector.data.direct.DirectHelperOwnerMode
import com.bydcollector.collector.maintenance.ArchiveStorageJobMode
import com.bydcollector.collector.maintenance.ArchiveStorageJobStatus
import com.bydcollector.collector.maintenance.ArchiveStorageItemPhase
import com.bydcollector.collector.maintenance.ArchiveStorageItemState
import com.bydcollector.collector.maintenance.ArchiveStorageRetryPolicy
import com.bydcollector.collector.maintenance.ArchiveStorageItemsException
import com.bydcollector.collector.maintenance.ArchiveStorageItemsRead
import com.bydcollector.collector.maintenance.DbMaintenanceOperation
import com.bydcollector.collector.maintenance.DbMaintenanceRuntimeStatus
import com.bydcollector.collector.maintenance.StorageFormat
import com.bydcollector.collector.maintenance.StorageCutoverJournal
import com.bydcollector.collector.mqtt.HaDiscoveryBuilder
import com.bydcollector.collector.mqtt.HaMqttConfig
import com.bydcollector.collector.security.KeystoreSecretStore
import com.bydcollector.collector.util.dispatchOperationalEvent
import com.bydcollector.collector.util.sharedOperationalEventExecutor
import java.util.concurrent.Executor
import kotlin.math.round

//persistent user settings facade that also records operational events for later diagnostics
class CollectorSettings(
    context: Context,
    private val store: TelemetryStore? = null,
    private val eventExecutor: Executor = sharedOperationalEventExecutor
) {
    data class LegacyLocationMigration(
        val mqttCategories: Set<String>,
        val influxCategories: Set<String>,
        val sharedCategories: Boolean
    )

    private val appContext = context.applicationContext
    private val prefs = com.bydcollector.collector.runtime.RuntimePreferences.get(appContext)
    private val secretStore = KeystoreSecretStore(appContext)

    init {
        if (!com.bydcollector.collector.BuildConfig.RUNTIME_CLIENT) {
        migrateLegacyLocationCategories()
        migrateTripEndDelayToSeconds()
        migrateTelegramBuiltInTemplates()
        migrateLegacySecret(KEY_MQTT_USERNAME, SECRET_MQTT_USERNAME, KEY_MQTT_ENABLED)
        migrateLegacySecret(KEY_MQTT_PASSWORD, SECRET_MQTT_PASSWORD, KEY_MQTT_ENABLED)
        migrateLegacySecret(KEY_INFLUX_USERNAME, SECRET_INFLUX_USERNAME, KEY_INFLUX_ENABLED)
        migrateLegacySecret(KEY_INFLUX_PASSWORD, SECRET_INFLUX_PASSWORD, KEY_INFLUX_ENABLED)
        }
    }

    private fun haAllowed(channel: HaExportChannel, autoStart: Boolean): Boolean = autoStart ||
        if (com.bydcollector.collector.BuildConfig.RUNTIME_CLIENT) {
            com.bydcollector.collector.runtime.RuntimeClient.state.getBoolean("manual${channel.name}")
        } else HaRunSession.process.allows(channel, false)

    fun isAutoStartEnabled(): Boolean = prefs.getBoolean(KEY_AUTO_START, false)

    fun runtimeDemand(): RuntimeDemand {
        if (isUserShutdownRequested()) return RuntimeDemand()
        val resumed = taskRemovalDemand(prefs, LivePollSource.liveBootId)
        return RuntimeDemand(
            main = (isAutoStartEnabled() || resumed.main) && !isMainManuallyStopped(),
            debug = (isDebugAutoStartEnabled() || resumed.debug) && !isDebugManuallyStopped(),
            mqtt = haAllowed(HaExportChannel.MQTT, isMqttAutoStartEnabled()) &&
                !isMqttManuallyStopped(),
            influx = haAllowed(HaExportChannel.INFLUX, isInfluxAutoStartEnabled()) &&
                !isInfluxManuallyStopped(),
            telegram = isTelegramEnabled(),
            keepAlive = keepAliveConfig().anyEnabled,
            business = isTripHistoryEnabled() || isTelegramEnabled(),
            kpi = true
        )
    }

    fun rememberTaskRemoval(): Boolean = rememberTaskRemoval(
        prefs, LivePollSource.liveBootId,
        RuntimeDemand(
            main = isPollingEnabled() && !isMainManuallyStopped(),
            debug = isDebugPollingEnabled() && !isDebugManuallyStopped(),
            mqtt = isMqttEnabled(), influx = isInfluxEnabled()
        ), HaRunSession.process.observedPowerOn()
    )

    fun observeHaPower(raw: Long?): Boolean {
        val newSession = HaRunSession.process.observePower(raw)
        if (raw == null || raw < 0 || prefs.getString(KEY_TASK_REMOVED_BOOT, null) != LivePollSource.liveBootId) {
            return newSession
        }
        val on = raw > 0
        if (newSession || !prefs.contains(KEY_TASK_REMOVED_POWER) ||
            prefs.getBoolean(KEY_TASK_REMOVED_POWER, false) != on
        ) {
            prefs.edit().apply {
                putBoolean(KEY_TASK_REMOVED_POWER, on)
                if (newSession) {
                    remove(KEY_TASK_REMOVED_MQTT)
                    remove(KEY_TASK_REMOVED_INFLUX)
                }
            }.apply()
        }
        return newSession
    }

    fun hasActiveAccessWork(): Boolean {
        if (isUserShutdownRequested()) return false
        return (isPollingEnabled() && !isMainManuallyStopped()) ||
            (isDebugPollingEnabled() && !isDebugManuallyStopped()) ||
            isTripHistoryEnabled() || isTelegramEnabled() || runtimeDemand().kpi ||
            (isMqttEnabled() && !isMqttManuallyStopped()) ||
            (isInfluxEnabled() && !isInfluxManuallyStopped())
    }

    fun setAutoStartEnabled(enabled: Boolean, detail: String? = null) {
        prefs.edit().putBoolean(KEY_AUTO_START, enabled).apply()
        recordEvent(
            category = if (enabled) "auto_start_enabled" else "auto_start_disabled",
            message = if (enabled) AUTO_START_ENABLED_UK else AUTO_START_DISABLED_UK,
            detail = detail
        )
    }

    fun isUserShutdownRequested(): Boolean = prefs.getBoolean(KEY_USER_SHUTDOWN, false)

    fun setUserShutdownRequested(enabled: Boolean): Boolean {
        val persisted = prefs.edit().putBoolean(KEY_USER_SHUTDOWN, enabled).apply {
            if (enabled) remove(KEY_TASK_REMOVED_BOOT)
        }.commit()
        if (!persisted) return false
        recordEvent(
            category = if (enabled) "user_shutdown_enabled" else "user_shutdown_cleared",
            message = if (enabled) "User shutdown requested" else "User shutdown cleared"
        )
        return true
    }

    fun userShutdownPhase(): String = prefs.getString(KEY_USER_SHUTDOWN_PHASE, SHUTDOWN_PHASE_IDLE) ?: SHUTDOWN_PHASE_IDLE

    fun setUserShutdownPhase(phase: String, token: String? = null, detail: String? = null): Boolean {
        require(phase in setOf(SHUTDOWN_PHASE_IDLE, SHUTDOWN_PHASE_STOPPING, SHUTDOWN_PHASE_HANDOFF, SHUTDOWN_PHASE_ERROR))
        val editor = prefs.edit().putString(KEY_USER_SHUTDOWN_PHASE, phase)
        if (token == null) editor.remove(KEY_USER_SHUTDOWN_TOKEN) else editor.putString(KEY_USER_SHUTDOWN_TOKEN, token)
        if (detail == null) editor.remove(KEY_USER_SHUTDOWN_DETAIL) else editor.putString(
            KEY_USER_SHUTDOWN_DETAIL, detail.replace('\n', ' ').take(512)
        )
        return editor.commit()
    }

    fun userShutdownToken(): String? = prefs.getString(KEY_USER_SHUTDOWN_TOKEN, null)

    fun userShutdownDetail(): String? = prefs.getString(KEY_USER_SHUTDOWN_DETAIL, null)

    fun rememberShutdownListenerStateIfAbsent(state: Int): Boolean = if (
        prefs.contains(KEY_SHUTDOWN_LISTENER_PREVIOUS_STATE)
    ) true else prefs.edit().putInt(KEY_SHUTDOWN_LISTENER_PREVIOUS_STATE, state).commit()

    fun shutdownListenerPreviousState(): Int? = if (prefs.contains(KEY_SHUTDOWN_LISTENER_PREVIOUS_STATE)) {
        prefs.getInt(KEY_SHUTDOWN_LISTENER_PREVIOUS_STATE, Int.MIN_VALUE).takeIf { it != Int.MIN_VALUE }
    } else null

    fun clearShutdownListenerPreviousState(): Boolean = prefs.edit().remove(KEY_SHUTDOWN_LISTENER_PREVIOUS_STATE).commit()

    /** Returns true only when the complete suppression state is durably cleared. */
    fun clearUserShutdownRequestIfSet(): Boolean {
        val persisted = prefs.edit()
            .putBoolean(KEY_USER_SHUTDOWN, false)
            .putString(KEY_USER_SHUTDOWN_PHASE, SHUTDOWN_PHASE_IDLE)
            .remove(KEY_USER_SHUTDOWN_TOKEN)
            .remove(KEY_USER_SHUTDOWN_DETAIL)
            .commit()
        if (!persisted) return false
        recordEvent(category = "user_shutdown_cleared", message = "User shutdown cleared")
        return true
    }

    fun isMainManuallyStopped(): Boolean = prefs.getBoolean(KEY_MAIN_MANUAL_STOP, false)

    fun setMainManuallyStopped(stopped: Boolean) {
        prefs.edit().putBoolean(KEY_MAIN_MANUAL_STOP, stopped).apply()
    }

    fun isDebugManuallyStopped(): Boolean = prefs.getBoolean(KEY_DEBUG_MANUAL_STOP, false)

    fun setDebugManuallyStopped(stopped: Boolean) {
        prefs.edit().putBoolean(KEY_DEBUG_MANUAL_STOP, stopped).apply()
    }

    fun isMqttManuallyStopped(): Boolean = prefs.getBoolean(KEY_MQTT_MANUAL_STOP, false)

    fun setMqttManuallyStopped(stopped: Boolean) {
        prefs.edit().putBoolean(KEY_MQTT_MANUAL_STOP, stopped).apply()
    }

    fun isInfluxManuallyStopped(): Boolean = prefs.getBoolean(KEY_INFLUX_MANUAL_STOP, false)

    fun setInfluxManuallyStopped(stopped: Boolean) {
        prefs.edit().putBoolean(KEY_INFLUX_MANUAL_STOP, stopped).apply()
    }

    fun clearRuntimeManualStops(includeCollection: Boolean = true) {
        prefs.edit().apply {
            if (includeCollection) {
                putBoolean(KEY_MAIN_MANUAL_STOP, false)
                putBoolean(KEY_DEBUG_MANUAL_STOP, false)
            }
        }
            .putBoolean(KEY_MQTT_MANUAL_STOP, false)
            .putBoolean(KEY_INFLUX_MANUAL_STOP, false)
            .apply()
    }

    fun isPollingEnabled(): Boolean = prefs.getBoolean(KEY_POLLING_ENABLED, false)

    fun setPollingEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_POLLING_ENABLED, enabled).apply {
            if (!enabled) remove(KEY_TASK_REMOVED_MAIN)
        }.apply()
        recordEvent(
            category = if (enabled) "polling_enabled" else "polling_disabled",
            message = "Polling ${if (enabled) "enabled" else "disabled"}"
        )
    }

    fun mainHelperOwnerMode(): DirectHelperOwnerMode {
        return if (
            isPollingEnabled() &&
            !isMainManuallyStopped() || runtimeDemand().business || runtimeDemand().kpi
        ) {
            DirectHelperOwnerMode.APP_GAP_SPOOL
        } else {
            DirectHelperOwnerMode.APP
        }
    }

    fun markHelperReplacementPending(): Boolean = prefs.edit()
        .putBoolean(KEY_HELPER_REPLACEMENT_PENDING, true)
        .commit()

    fun helperReplacementPending(installedUpdateTimeMs: Long?): Boolean =
        prefs.getBoolean(KEY_HELPER_REPLACEMENT_PENDING, false) ||
            installedUpdateTimeMs == null || installedUpdateTimeMs <= 0L ||
            prefs.getLong(KEY_HELPER_CONFIRMED_UPDATE_TIME_MS, 0L) != installedUpdateTimeMs

    fun confirmHelperReplacement(installedUpdateTimeMs: Long): Boolean {
        if (installedUpdateTimeMs <= 0L) return false
        return prefs.edit()
            .putLong(KEY_HELPER_CONFIRMED_UPDATE_TIME_MS, installedUpdateTimeMs)
            .putBoolean(KEY_HELPER_REPLACEMENT_PENDING, false)
            .commit()
    }

    fun keepAliveLaunchMatches(installedApkPath: String, installedUpdateTimeMs: Long): Boolean =
        installedApkPath.isNotBlank() && installedUpdateTimeMs > 0L &&
            prefs.getString(KEY_KEEP_ALIVE_LAUNCH_SOURCE_DIR, null) == installedApkPath &&
            prefs.getLong(KEY_KEEP_ALIVE_LAUNCH_UPDATE_TIME_MS, 0L) == installedUpdateTimeMs

    fun confirmKeepAliveLaunch(installedApkPath: String, installedUpdateTimeMs: Long): Boolean {
        if (installedApkPath.isBlank() || installedUpdateTimeMs <= 0L) return false
        return prefs.edit()
            .putString(KEY_KEEP_ALIVE_LAUNCH_SOURCE_DIR, installedApkPath)
            .putLong(KEY_KEEP_ALIVE_LAUNCH_UPDATE_TIME_MS, installedUpdateTimeMs)
            .commit()
    }

    fun helperReplacementAllowed(): Boolean {
        if (isUserShutdownRequested()) return false
        val demand = runtimeDemand()
        // Independent consumers need the current helper even when neither database records.
        return demand.business || demand.kpi ||
            isPollingEnabled() && !isMainManuallyStopped() ||
            isDebugPollingEnabled() && !isDebugManuallyStopped()
    }

    fun isDebugPollingEnabled(): Boolean = prefs.getBoolean(KEY_DEBUG_POLLING_ENABLED, false)

    fun setDebugPollingEnabled(enabled: Boolean) {
        if (isDebugPollingEnabled() == enabled && (enabled || !prefs.contains(KEY_TASK_REMOVED_DEBUG))) return
        prefs.edit().putBoolean(KEY_DEBUG_POLLING_ENABLED, enabled).apply {
            if (!enabled) remove(KEY_TASK_REMOVED_DEBUG)
        }.apply()
        recordEvent(
            category = if (enabled) "debug_polling_enabled" else "debug_polling_disabled",
            message = "Debug polling ${if (enabled) "enabled" else "disabled"}"
        )
    }

    fun isDebugAutoStartEnabled(): Boolean = prefs.getBoolean(KEY_DEBUG_AUTO_START, false)

    fun auxVoltageSource(): AuxVoltageSource =
        if (prefs.getBoolean(KEY_USE_AUX_SUPPLY, false)) AuxVoltageSource.SUPPLY else AuxVoltageSource.BATTERY

    fun setAuxVoltageSource(source: AuxVoltageSource) {
        if (source == auxVoltageSource()) return
        check(prefs.edit().putBoolean(KEY_USE_AUX_SUPPLY, source == AuxVoltageSource.SUPPLY).commit()) {
            "Could not persist 12 V source ${source.fieldKey}"
        }
        recordEvent("aux_voltage_source", "12 V source changed", "source=${source.fieldKey}")
    }

    fun setDebugAutoStartEnabled(enabled: Boolean, detail: String? = null) {
        prefs.edit().putBoolean(KEY_DEBUG_AUTO_START, enabled).apply()
        recordEvent(
            category = if (enabled) "debug_auto_start_enabled" else "debug_auto_start_disabled",
            message = "Debug autostart ${if (enabled) "enabled" else "disabled"}",
            detail = detail
        )
    }

    fun mqttConfig(includeCredentials: Boolean = true): HaMqttConfig {
        //builds an immutable snapshot so async mqtt work uses one consistent set of settings
        return HaMqttConfig(
            enabled = isMqttEnabled(),
            discoveryEnabled = true,
            host = mqttHost(),
            port = mqttPort(),
            username = if (includeCredentials) mqttUsername().takeIf { it.isNotBlank() } else null,
            password = if (includeCredentials) mqttPassword().takeIf { it.isNotBlank() } else null,
            clientId = mqttClientId(),
            topicPrefix = mqttTopicPrefix(),
            discoveryPrefix = mqttDiscoveryPrefix(),
            deviceId = mqttDeviceId(),
            deviceIdentifier = mqttDeviceIdentifier(),
            deviceName = mqttDeviceName(),
            deviceModel = mqttDeviceModel(),
            enabledCategories = mqttEnabledCategories(),
            categoryRevisions = mqttCategoryRevisions(),
            alternativeHost = mqttAlternativeHost(),
            alternativePort = mqttAlternativePort()
        )
    }

    fun isMqttEnabled(): Boolean = prefs.getBoolean(KEY_MQTT_ENABLED, false) &&
        haAllowed(HaExportChannel.MQTT, isMqttAutoStartEnabled()) && !isMqttManuallyStopped()

    fun setMqttEnabled(enabled: Boolean) {
        if (prefs.getBoolean(KEY_MQTT_ENABLED, false) == enabled && (enabled || !prefs.contains(KEY_TASK_REMOVED_MQTT))) return
        prefs.edit().putBoolean(KEY_MQTT_ENABLED, enabled).apply {
            if (!enabled) remove(KEY_TASK_REMOVED_MQTT)
        }.apply()
        recordEvent(
            category = if (enabled) "mqtt_enabled" else "mqtt_disabled",
            message = "MQTT ${if (enabled) "enabled" else "disabled"}"
        )
    }

    fun isMqttAutoStartEnabled(): Boolean = prefs.getBoolean(KEY_MQTT_AUTO_START, false)

    fun setMqttAutoStartEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_MQTT_AUTO_START, enabled).apply()
        recordEvent(
            category = if (enabled) "mqtt_auto_start_enabled" else "mqtt_auto_start_disabled",
            message = "MQTT auto-start ${if (enabled) "enabled" else "disabled"}"
        )
    }

    fun mqttHost(): String = prefs.getString(KEY_MQTT_HOST, "") ?: ""

    fun setMqttHost(host: String) {
        prefs.edit().putString(KEY_MQTT_HOST, host.trim()).apply()
    }

    fun mqttPort(): Int = prefs.getInt(KEY_MQTT_PORT, DEFAULT_MQTT_PORT)

    fun setMqttPort(port: Int) {
        prefs.edit().putInt(KEY_MQTT_PORT, port).apply()
    }

    fun mqttAlternativeHost(): String? {
        return prefs.getString(KEY_MQTT_ALTERNATIVE_HOST, null)
            ?.trim()
            ?.takeIf { it.isNotBlank() }
    }

    fun setMqttAlternativeHost(host: String?) {
        prefs.edit().apply {
            if (host.isNullOrBlank()) remove(KEY_MQTT_ALTERNATIVE_HOST)
            else putString(KEY_MQTT_ALTERNATIVE_HOST, host.trim())
        }.apply()
    }

    fun mqttAlternativePort(): Int? {
        if (!prefs.contains(KEY_MQTT_ALTERNATIVE_PORT)) return null
        return prefs.getInt(KEY_MQTT_ALTERNATIVE_PORT, 0)
    }

    fun setMqttAlternativePort(port: Int?) {
        prefs.edit().apply {
            if (port == null) remove(KEY_MQTT_ALTERNATIVE_PORT)
            else putInt(KEY_MQTT_ALTERNATIVE_PORT, port)
        }.apply()
    }

    fun mqttUsername(): String = secretValue(SECRET_MQTT_USERNAME)

    fun setMqttUsername(username: String): Boolean =
        writeSecret(SECRET_MQTT_USERNAME, username, KEY_MQTT_USERNAME, KEY_MQTT_ENABLED)

    fun mqttPassword(): String = secretValue(SECRET_MQTT_PASSWORD)

    fun setMqttPassword(password: String): Boolean =
        writeSecret(SECRET_MQTT_PASSWORD, password, KEY_MQTT_PASSWORD, KEY_MQTT_ENABLED)

    fun mqttClientId(): String {
        return prefs.getString(KEY_MQTT_CLIENT_ID, HaMqttConfig.DEFAULT_CLIENT_ID)
            ?.ifBlank { HaMqttConfig.DEFAULT_CLIENT_ID }
            ?: HaMqttConfig.DEFAULT_CLIENT_ID
    }

    fun setMqttClientId(clientId: String) {
        prefs.edit().putString(
            KEY_MQTT_CLIENT_ID,
            clientId.ifBlank { HaMqttConfig.DEFAULT_CLIENT_ID }
        ).apply()
    }

    fun mqttTopicPrefix(): String {
        return prefs.getString(KEY_MQTT_TOPIC_PREFIX, HaMqttConfig.DEFAULT_TOPIC_PREFIX)
            ?: HaMqttConfig.DEFAULT_TOPIC_PREFIX
    }

    fun setMqttTopicPrefix(topicPrefix: String) {
        prefs.edit().putString(
            KEY_MQTT_TOPIC_PREFIX,
            topicPrefix.trim('/').ifBlank { HaMqttConfig.DEFAULT_TOPIC_PREFIX }
        ).apply()
    }

    fun mqttDiscoveryPrefix(): String {
        return prefs.getString(KEY_MQTT_DISCOVERY_PREFIX, HaMqttConfig.DEFAULT_DISCOVERY_PREFIX)
            ?: HaMqttConfig.DEFAULT_DISCOVERY_PREFIX
    }

    fun setMqttDiscoveryPrefix(discoveryPrefix: String) {
        prefs.edit().putString(
            KEY_MQTT_DISCOVERY_PREFIX,
            discoveryPrefix.trim('/').ifBlank { HaMqttConfig.DEFAULT_DISCOVERY_PREFIX }
        ).apply()
    }

    fun mqttDeviceId(): String {
        return prefs.getString(KEY_MQTT_DEVICE_ID, HaDiscoveryBuilder.DEVICE_ID)
            ?.ifBlank { HaDiscoveryBuilder.DEVICE_ID }
            ?: HaDiscoveryBuilder.DEVICE_ID
    }

    fun setMqttDeviceId(deviceId: String) {
        prefs.edit().putString(
            KEY_MQTT_DEVICE_ID,
            deviceId.ifBlank { HaDiscoveryBuilder.DEVICE_ID }
        ).apply()
    }

    fun mqttDeviceIdentifier(): String {
        return prefs.getString(KEY_MQTT_DEVICE_IDENTIFIER, HaDiscoveryBuilder.DEVICE_IDENTIFIER)
            ?.ifBlank { HaDiscoveryBuilder.DEVICE_IDENTIFIER }
            ?: HaDiscoveryBuilder.DEVICE_IDENTIFIER
    }

    fun setMqttDeviceIdentifier(deviceIdentifier: String) {
        prefs.edit().putString(
            KEY_MQTT_DEVICE_IDENTIFIER,
            deviceIdentifier.ifBlank { HaDiscoveryBuilder.DEVICE_IDENTIFIER }
        ).apply()
    }

    fun mqttDeviceName(): String {
        return prefs.getString(KEY_MQTT_DEVICE_NAME, HaDiscoveryBuilder.DEVICE_NAME)
            ?.ifBlank { HaDiscoveryBuilder.DEVICE_NAME }
            ?: HaDiscoveryBuilder.DEVICE_NAME
    }

    fun setMqttDeviceName(deviceName: String) {
        prefs.edit().putString(
            KEY_MQTT_DEVICE_NAME,
            deviceName.ifBlank { HaDiscoveryBuilder.DEVICE_NAME }
        ).apply()
    }

    fun mqttDeviceModel(): String {
        return prefs.getString(KEY_MQTT_DEVICE_MODEL, HaDiscoveryBuilder.DEVICE_MODEL)
            ?.ifBlank { HaDiscoveryBuilder.DEVICE_MODEL }
            ?: HaDiscoveryBuilder.DEVICE_MODEL
    }

    fun setMqttDeviceModel(deviceModel: String) {
        prefs.edit().putString(
            KEY_MQTT_DEVICE_MODEL,
            deviceModel.ifBlank { HaDiscoveryBuilder.DEVICE_MODEL }
        ).apply()
    }

    /** Commits one MQTT draft through the owner guard so identity rejection cannot partially save it. */
    fun saveMqttConfiguration(
        config: HaMqttConfig,
        usernameUpdate: String? = null,
        passwordUpdate: String? = null
    ): Boolean {
        val removals = arrayListOf<String>()
        val changes = Bundle().apply {
            putString(KEY_MQTT_HOST, config.host.trim())
            putInt(KEY_MQTT_PORT, config.port)
            config.alternativeHost?.trim()?.takeIf(String::isNotBlank)?.let { putString(KEY_MQTT_ALTERNATIVE_HOST, it) }
                ?: removals.add(KEY_MQTT_ALTERNATIVE_HOST)
            config.alternativePort?.let { putInt(KEY_MQTT_ALTERNATIVE_PORT, it) }
                ?: removals.add(KEY_MQTT_ALTERNATIVE_PORT)
            putString(KEY_MQTT_CLIENT_ID, config.clientId.ifBlank { HaMqttConfig.DEFAULT_CLIENT_ID })
            putString(KEY_MQTT_TOPIC_PREFIX, config.normalizedTopicPrefix())
            putString(KEY_MQTT_DISCOVERY_PREFIX, config.normalizedDiscoveryPrefix())
            putString(KEY_MQTT_DEVICE_ID, config.normalizedDeviceId())
            putString(KEY_MQTT_DEVICE_IDENTIFIER, config.deviceIdentifier.ifBlank { HaDiscoveryBuilder.DEVICE_IDENTIFIER })
            putString(KEY_MQTT_DEVICE_NAME, config.deviceName.ifBlank { HaDiscoveryBuilder.DEVICE_NAME })
            putString(KEY_MQTT_DEVICE_MODEL, config.deviceModel.ifBlank { HaDiscoveryBuilder.DEVICE_MODEL })
            usernameUpdate?.let { putString(com.bydcollector.collector.runtime.RuntimePreferences.MQTT_USERNAME_EDIT_KEY, it) }
            passwordUpdate?.let { putString(com.bydcollector.collector.runtime.RuntimePreferences.MQTT_PASSWORD_EDIT_KEY, it) }
        }

        if (com.bydcollector.collector.BuildConfig.RUNTIME_CLIENT) {
            val editor = prefs.edit()
            changes.keySet().forEach { key ->
                @Suppress("DEPRECATION") val value = changes.get(key)
                when (value) {
                    is String -> editor.putString(key, value)
                    is Int -> editor.putInt(key, value)
                    else -> error("Unsupported MQTT configuration value")
                }
            }
            removals.forEach(editor::remove)
            return editor.commit()
        }

        val response = com.bydcollector.collector.runtime.RuntimePreferences.editOwner(
            appContext,
            prefs,
            Bundle().apply {
                putBundle("changes", changes)
                putStringArrayList("remove", removals)
            }
        )
        return response.getBoolean("committed") && response.getBoolean("credentialsStored", true)
    }

    fun mqttEnabledCategories(): Set<String> {
        return prefs.getStringSet(KEY_MQTT_CATEGORIES, HaIntegrationCategories.defaults)
            ?.toSet()
            ?: HaIntegrationCategories.defaults
    }

    private fun mqttCategoryRevisions() = HaIntegrationCategories.visible.associateWith {
        prefs.getLong("mqtt.categoryRevision.$it", 0L)
    }

    fun mqttPermissions() = mqttEnabledCategories() to mqttCategoryRevisions()

    fun setMqttCategoryEnabled(category: String, enabled: Boolean) {
        if (prefs is com.bydcollector.collector.runtime.RuntimePreferences) {
            prefs.setOwnerSwitch(KEY_MQTT_CATEGORIES, enabled, category)
            return
        }
        com.bydcollector.collector.mqtt.MqttPublicationGate.withLock {
            val categories = mqttEnabledCategories().toMutableSet()
            if (enabled == categories.contains(category)) return@withLock
            if (enabled) categories.add(category) else categories.remove(category)
            val key = "mqtt.categoryRevision.$category"
            check(prefs.edit().putStringSet(KEY_MQTT_CATEGORIES, categories)
                .putLong(key, prefs.getLong(key, 0L) + 1).commit()) { "Cannot persist MQTT category permission" }
        }
    }

    fun influxConfig(includeCredentials: Boolean = true): InfluxConfig {
        //shares category selection with mqtt by default so ha live state and history stay aligned
        return InfluxConfig(
            enabled = isInfluxEnabled(),
            host = influxHost(),
            port = influxPort(),
            database = influxDatabase(),
            username = if (includeCredentials) influxUsername().takeIf { it.isNotBlank() } else null,
            password = if (includeCredentials) influxPassword().takeIf { it.isNotBlank() } else null,
            measurement = influxMeasurement(),
            enabledCategories = effectiveInfluxCategories(),
            alternativeHost = influxAlternativeHost(),
            alternativePort = influxAlternativePort(),
            vehicleId = influxVehicleId()
        )
    }

    fun isInfluxEnabled(): Boolean = prefs.getBoolean(KEY_INFLUX_ENABLED, false) &&
        haAllowed(HaExportChannel.INFLUX, isInfluxAutoStartEnabled()) && !isInfluxManuallyStopped()

    fun setInfluxEnabled(enabled: Boolean) {
        if (prefs.getBoolean(KEY_INFLUX_ENABLED, false) == enabled && (enabled || !prefs.contains(KEY_TASK_REMOVED_INFLUX))) return
        prefs.edit().putBoolean(KEY_INFLUX_ENABLED, enabled).apply {
            if (!enabled) remove(KEY_TASK_REMOVED_INFLUX)
        }.apply()
        recordEvent(
            category = if (enabled) "influx_enabled" else "influx_disabled",
            message = "InfluxDB export ${if (enabled) "enabled" else "disabled"}"
        )
    }

    fun isInfluxAutoStartEnabled(): Boolean = prefs.getBoolean(KEY_INFLUX_AUTO_START, false)

    fun setInfluxAutoStartEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_INFLUX_AUTO_START, enabled).apply()
        recordEvent(
            category = if (enabled) "influx_auto_start_enabled" else "influx_auto_start_disabled",
            message = "InfluxDB auto-start ${if (enabled) "enabled" else "disabled"}"
        )
    }

    fun isHaSharedCategoriesEnabled(): Boolean = prefs.getBoolean(KEY_HA_SHARED_CATEGORIES, true)

    fun setHaSharedCategoriesEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_HA_SHARED_CATEGORIES, enabled).apply()
        recordEvent(
            category = if (enabled) "ha_shared_categories_enabled" else "ha_shared_categories_disabled",
            message = "HA shared categories ${if (enabled) "enabled" else "disabled"}"
        )
    }

    fun isUpdateAutoCheckEnabled(): Boolean = prefs.getBoolean(KEY_UPDATE_AUTO_CHECK, true)

    fun isUpdateHintEnabled(): Boolean = prefs.getBoolean(KEY_UPDATE_HINT_ENABLED, true)

    fun setUpdateHintEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_UPDATE_HINT_ENABLED, enabled).apply()
    }

    fun updateHintAppearance(): UpdateHintAppearance {
        val defaults = UpdateHintAppearance()
        return UpdateHintAppearance(
            prefs.getInt("updateHintTransparency", defaults.transparencyPercent),
            prefs.getInt("updateHintCorner", defaults.cornerRadiusDp),
            prefs.getInt("updateHintBorderWidth", defaults.borderWidthDp),
            prefs.getInt("updateHintBorderColor", defaults.borderArgb),
            prefs.getInt("updateHintSize", defaults.sizePercent)
        ).normalized()
    }

    fun setUpdateHintAppearance(appearance: UpdateHintAppearance) {
        val value = appearance.normalized()
        prefs.edit()
            .putInt("updateHintTransparency", value.transparencyPercent)
            .putInt("updateHintCorner", value.cornerRadiusDp)
            .putInt("updateHintBorderWidth", value.borderWidthDp)
            .putInt("updateHintBorderColor", value.borderArgb)
            .putInt("updateHintSize", value.sizePercent)
            .apply()
    }

    fun setUpdateAutoCheckEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_UPDATE_AUTO_CHECK, enabled).apply()
        recordEvent(
            category = if (enabled) "update_auto_check_enabled" else "update_auto_check_disabled",
            message = "Update auto-check ${if (enabled) "enabled" else "disabled"}"
        )
    }

    fun isTailscaleActivationEnabled(): Boolean = prefs.getBoolean(KEY_TAILSCALE_ACTIVATION, false)

    fun setTailscaleActivationEnabled(enabled: Boolean) {
        if (enabled) clearTailscaleActivationAttempt()
        prefs.edit().putBoolean(KEY_TAILSCALE_ACTIVATION, enabled).apply()
        recordEvent(
            category = if (enabled) "tailscale_activation_enabled" else "tailscale_activation_disabled",
            message = "Tailscale activation ${if (enabled) "enabled" else "disabled"}"
        )
    }

    fun tailscaleActivationLastAttemptAtMs(): Long = prefs.getLong(KEY_TAILSCALE_ACTIVATION_LAST_ATTEMPT_AT_MS, 0L)

    fun setTailscaleActivationLastAttemptAtMs(value: Long) {
        prefs.edit().putLong(KEY_TAILSCALE_ACTIVATION_LAST_ATTEMPT_AT_MS, value).apply()
    }

    fun clearTailscaleActivationAttempt() {
        prefs.edit().remove(KEY_TAILSCALE_ACTIVATION_LAST_ATTEMPT_AT_MS).apply()
    }

    fun isTelegramEnabled(): Boolean = prefs.getBoolean(KEY_TELEGRAM_ENABLED, false)
    internal fun bindBusinessBoot() = com.bydcollector.collector.telegram.TelegramCommandActivation.bindBoot(prefs)
    internal fun telegramTimeline() = com.bydcollector.collector.telegram.TelegramCommandActivation.timeline(prefs)

    fun setTelegramEnabled(enabled: Boolean) {
        com.bydcollector.collector.telegram.TelegramCommandActivation.set(prefs, KEY_TELEGRAM_ENABLED, enabled)
        recordEvent(
            category = if (enabled) "telegram_enabled" else "telegram_disabled",
            message = "Telegram ${if (enabled) "enabled" else "disabled"}"
        )
    }

    fun isTelegramCommandsEnabled(): Boolean = prefs.getBoolean(KEY_TELEGRAM_COMMANDS_ENABLED, false)
    fun setTelegramCommandsEnabled(enabled: Boolean) =
        com.bydcollector.collector.telegram.TelegramCommandActivation.set(prefs, KEY_TELEGRAM_COMMANDS_ENABLED, enabled)
    fun telegramCommandConfig() = com.bydcollector.collector.telegram.TelegramCommands.decode(prefs.getString("telegramCommandConfig", null))
    fun setTelegramCommandConfig(value: Map<com.bydcollector.collector.telegram.TelegramCommand, com.bydcollector.collector.telegram.TelegramCommandConfig>) {
        check(prefs.edit().putString("telegramCommandConfig", com.bydcollector.collector.telegram.TelegramCommands.encode(value)).commit())
    }
    fun telegramCommandPeriods(): String = prefs.getString(com.bydcollector.collector.telegram.TelegramCommandActivation.PERIODS, "[]")!!
    fun telegramCommandCredentialsAt(): Long = prefs.getLong("telegramCommandCredentialsAt", 0)
    fun telegramCommandCredentialRevision(): Long = prefs.getLong("telegramCommandCredentialRevision", 0)
    fun telegramCommandStatus(): String? = prefs.getString("telegramCommandStatus", null)
    fun setTelegramCommandStatus(value: String?) { prefs.edit().putString("telegramCommandStatus", value).apply() }

    fun telegramChatId(): String = prefs.getString(KEY_TELEGRAM_CHAT_ID, "") ?: ""

    fun setTelegramChatId(chatId: String) {
        check(applyTelegramCredentials(chatId = chatId)) { "Telegram credentials were not persisted" }
    }

    fun telegramBotToken(): String = secretStore.read(SECRET_TELEGRAM_BOT_TOKEN).orEmpty()

    fun isTelegramBotTokenSet(): Boolean = secretStore.contains(SECRET_TELEGRAM_BOT_TOKEN)

    fun setTelegramBotToken(token: String): Boolean = applyTelegramCredentials(token = token)

    fun clearTelegramBotToken(): Boolean = applyTelegramCredentials(clearToken = true)

    fun applyTelegramCredentials(token: String? = null, chatId: String? = null, clearToken: Boolean = false): Boolean {
        if (com.bydcollector.collector.BuildConfig.RUNTIME_CLIENT) {
            val result = com.bydcollector.collector.runtime.RuntimeEndpoint.call(appContext, "telegram.credentials", Bundle().apply {
                token?.let { putString("token", it) }
                chatId?.let { putString("chat", it) }
                putBoolean("clear", clearToken)
            })
            result.getString("secretErrorType")?.let { type ->
                throw com.bydcollector.collector.security.SecretAccessException(SECRET_TELEGRAM_BOT_TOKEN,
                    "replace", type, result.getString("secretErrorDetail").orEmpty())
            }
            com.bydcollector.collector.runtime.RuntimePreferences.refresh(appContext)
            return result.getBoolean("ok")
        }
        return synchronized(com.bydcollector.collector.telegram.TelegramCredentials.lock) {
            val nextToken = token?.trim()?.takeIf(String::isNotEmpty)
            val nextChat = chatId?.trim()
            require(nextToken == null || com.bydcollector.collector.telegram.TelegramCredentials.tokenValid(nextToken)) {
                "Telegram bot token format is invalid"
            }
            require(nextChat.isNullOrEmpty() || com.bydcollector.collector.telegram.TelegramCredentials.chatValid(nextChat)) {
                "Telegram chat id format is invalid"
            }
            val tokenChanged = clearToken || nextToken != null && nextToken != telegramBotToken()
            val chatChanged = nextChat != null && nextChat != telegramChatId()
            if (!tokenChanged && !chatChanged) return@synchronized true
            (appContext as? com.bydcollector.collector.BydCollectorApplication)?.telegramCommandRuntime?.credentialsChanging()
            val written = try {
                when {
                    clearToken -> secretStore.clear(SECRET_TELEGRAM_BOT_TOKEN)
                    tokenChanged -> writeSecret(SECRET_TELEGRAM_BOT_TOKEN, checkNotNull(nextToken))
                    else -> true
                }
            } catch (error: com.bydcollector.collector.security.SecretAccessException) {
                try {
                    setTelegramEnabled(false)
                    setTelegramConnectionStatus("storage_error", error.originalType)
                    CollectorServiceController.reconcileTelegram(appContext)
                } catch (cleanup: Exception) { error.addSuppressed(cleanup) }
                throw error
            }
            if (!written) {
                recordEvent("telegram_credential_persist_failed", "Telegram credential persistence returned false",
                    "stage=${if (clearToken) "clear" else "replace"} original_cause=unavailable")
                setTelegramEnabled(false)
                setTelegramConnectionStatus("storage_error", "keystore")
                return@synchronized false
            }
            check(prefs.edit().apply {
                if (chatChanged) putString(KEY_TELEGRAM_CHAT_ID, nextChat)
                putLong("telegramCommandCredentialsAt", System.currentTimeMillis() / 1000 * 1000)
                putLong("telegramCommandCredentialRevision", telegramCommandCredentialRevision() + 1)
                putString("telegramConnectionStatus", "not_tested")
                remove(KEY_TELEGRAM_CONNECTION_MESSAGE)
                remove("telegramCommandStatus")
            }.commit()) { "Telegram credential revision was not persisted" }
            true
        }
    }

    fun isTelegramSendLocationEnabled(): Boolean = prefs.getBoolean(KEY_TELEGRAM_SEND_LOCATION, false)

    fun setTelegramSendLocationEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_TELEGRAM_SEND_LOCATION, enabled).apply()
    }

    fun telegramNavigatorMask(): Int = TelegramNavigatorMask.sanitize(
        prefs.getInt(KEY_TELEGRAM_NAVIGATOR_MASK, DEFAULT_TELEGRAM_NAVIGATOR_MASK)
    )

    fun setTelegramNavigatorMask(mask: Int) {
        prefs.edit().putInt(KEY_TELEGRAM_NAVIGATOR_MASK, TelegramNavigatorMask.sanitize(mask)).apply()
    }

    fun isTripHistoryEnabled(): Boolean = prefs.getBoolean(KEY_TRIP_HISTORY, true)

    fun setTripHistoryEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_TRIP_HISTORY, enabled).apply()
    }

    fun tripSpeedGreenThreshold(): Int = prefs.getInt(KEY_TRIP_SPEED_GREEN, DEFAULT_TRIP_SPEED_GREEN).coerceIn(0, 300)
    fun tripSpeedYellowThreshold(): Int = prefs.getInt(KEY_TRIP_SPEED_YELLOW, DEFAULT_TRIP_SPEED_YELLOW).coerceIn(0, 300)
    fun tripConsumptionGreenThreshold(): Int = prefs.getInt(KEY_TRIP_CONSUMPTION_GREEN, DEFAULT_TRIP_CONSUMPTION_GREEN).coerceIn(0, 300)
    fun tripConsumptionYellowThreshold(): Int = prefs.getInt(KEY_TRIP_CONSUMPTION_YELLOW, DEFAULT_TRIP_CONSUMPTION_YELLOW).coerceIn(0, 300)

    fun setTripSpeedThresholds(green: Int, yellow: Int) {
        prefs.edit()
            .putInt(KEY_TRIP_SPEED_GREEN, green.coerceIn(0, 300))
            .putInt(KEY_TRIP_SPEED_YELLOW, yellow.coerceIn(0, 300))
            .apply()
    }

    fun setTripConsumptionThresholds(green: Int, yellow: Int) {
        prefs.edit()
            .putInt(KEY_TRIP_CONSUMPTION_GREEN, green.coerceIn(0, 300))
            .putInt(KEY_TRIP_CONSUMPTION_YELLOW, yellow.coerceIn(0, 300))
            .apply()
    }

    fun isTelegramEventEnabled(eventKey: String): Boolean {
        return prefs.getBoolean("$KEY_TELEGRAM_EVENT_PREFIX$eventKey", false)
    }

    fun setTelegramEventEnabled(eventKey: String, enabled: Boolean) {
        prefs.edit().putBoolean("$KEY_TELEGRAM_EVENT_PREFIX$eventKey", enabled).apply()
    }

    fun telegramTemplate(eventKey: String): String? {
        val saved = prefs.getString("$KEY_TELEGRAM_TEMPLATE_PREFIX$eventKey", null) ?: return null
        val event = TelegramEventType.fromKey(eventKey) ?: return saved
        if (!TelegramBuiltInTemplates.isKnownBuiltIn(event, saved)) return saved
        return TelegramBuiltInTemplates.defaultTemplate(
            event,
            if (uiLanguageCode() == "en") TelegramTemplateLanguage.EN else TelegramTemplateLanguage.UK
        )
    }

    fun setTelegramTemplate(eventKey: String, template: String) {
        prefs.edit().putString("$KEY_TELEGRAM_TEMPLATE_PREFIX$eventKey", template).apply()
    }

    fun clearTelegramTemplate(eventKey: String) {
        prefs.edit().remove("$KEY_TELEGRAM_TEMPLATE_PREFIX$eventKey").apply()
    }

    fun telegramTripTemplateLimitState(): TelegramPayloadLimitState {
        val saved = prefs.getString(KEY_TELEGRAM_TRIP_TEMPLATE_LIMIT_STATE, null)
        return TelegramPayloadLimitState.entries.firstOrNull { it.name == saved }
            ?: TelegramPayloadLimitState.NONE
    }

    fun telegramTripTemplateLimitRevision(): Long = synchronized(TELEGRAM_TRIP_TEMPLATE_LIMIT_LOCK) {
        prefs.getLong(KEY_TELEGRAM_TRIP_TEMPLATE_LIMIT_REVISION, 0L)
    }

    fun setTelegramTripTemplateLimitState(state: TelegramPayloadLimitState, expectedRevision: Long) {
        synchronized(TELEGRAM_TRIP_TEMPLATE_LIMIT_LOCK) {
            if (prefs.getLong(KEY_TELEGRAM_TRIP_TEMPLATE_LIMIT_REVISION, 0L) != expectedRevision) return
            if (telegramTripTemplateLimitState() == state) return
            prefs.edit().putString(KEY_TELEGRAM_TRIP_TEMPLATE_LIMIT_STATE, state.name).apply()
        }
    }

    fun resetTelegramTripTemplateLimitState() {
        synchronized(TELEGRAM_TRIP_TEMPLATE_LIMIT_LOCK) {
            val nextRevision = prefs.getLong(KEY_TELEGRAM_TRIP_TEMPLATE_LIMIT_REVISION, 0L) + 1L
            prefs.edit()
                .putLong(KEY_TELEGRAM_TRIP_TEMPLATE_LIMIT_REVISION, nextRevision)
                .putString(KEY_TELEGRAM_TRIP_TEMPLATE_LIMIT_STATE, TelegramPayloadLimitState.NONE.name)
                .apply()
        }
    }

    fun uiLanguageCode(): String = when (prefs.getString(KEY_UI_LANGUAGE_CODE, DEFAULT_UI_LANGUAGE_CODE)
        ?.trim()?.lowercase()) {
        "en" -> "en"
        else -> DEFAULT_UI_LANGUAGE_CODE
    }

    fun setUiLanguageCode(code: String) {
        prefs.edit().putString(
            KEY_UI_LANGUAGE_CODE,
            if (code.trim().lowercase() == "en") "en" else DEFAULT_UI_LANGUAGE_CODE
        ).apply()
    }

    fun telegramChargeStepPercent(): Int {
        return prefs.getInt(KEY_TELEGRAM_CHARGE_STEP, DEFAULT_TELEGRAM_CHARGE_STEP)
            .coerceIn(MIN_TELEGRAM_CHARGE_STEP, MAX_TELEGRAM_CHARGE_STEP)
    }

    fun setTelegramChargeStepPercent(value: Int) {
        prefs.edit().putInt(
            KEY_TELEGRAM_CHARGE_STEP,
            value.coerceIn(MIN_TELEGRAM_CHARGE_STEP, MAX_TELEGRAM_CHARGE_STEP)
        ).apply()
    }

    fun telegramAcEtaSelection(): ChargingEtaSelection = telegramEtaSelection(KEY_TELEGRAM_AC_ETA)

    fun telegramDcEtaSelection(): ChargingEtaSelection = telegramEtaSelection(KEY_TELEGRAM_DC_ETA)

    private fun telegramEtaSelection(key: String): ChargingEtaSelection =
        ChargingEtaSelection.entries.firstOrNull { it.name == prefs.getString(key, null) }
            ?: ChargingEtaSelection.CALCULATED

    fun setTelegramAcEtaSelection(value: ChargingEtaSelection) {
        prefs.edit().putString(KEY_TELEGRAM_AC_ETA, value.name).apply()
    }

    fun setTelegramDcEtaSelection(value: ChargingEtaSelection) {
        prefs.edit().putString(KEY_TELEGRAM_DC_ETA, value.name).apply()
    }

    fun telegramLowVoltageThreshold(): Float {
        return (round(prefs.getFloat(KEY_TELEGRAM_LOW_VOLTAGE, DEFAULT_TELEGRAM_LOW_VOLTAGE) * 10f) / 10f)
            .coerceIn(MIN_TELEGRAM_LOW_VOLTAGE, MAX_TELEGRAM_LOW_VOLTAGE)
    }

    fun setTelegramLowVoltageThreshold(value: Float) {
        prefs.edit().putFloat(
            KEY_TELEGRAM_LOW_VOLTAGE,
            (round(value * 10f) / 10f).coerceIn(MIN_TELEGRAM_LOW_VOLTAGE, MAX_TELEGRAM_LOW_VOLTAGE)
        ).apply()
    }

    fun telegramUnavailableDelayMinutes(): Int {
        return prefs.getInt(KEY_TELEGRAM_UNAVAILABLE_DELAY, DEFAULT_TELEGRAM_UNAVAILABLE_DELAY)
            .coerceIn(MIN_TELEGRAM_DELAY_MINUTES, MAX_TELEGRAM_DELAY_MINUTES)
    }

    fun setTelegramUnavailableDelayMinutes(value: Int) {
        prefs.edit().putInt(
            KEY_TELEGRAM_UNAVAILABLE_DELAY,
            value.coerceIn(MIN_TELEGRAM_DELAY_MINUTES, MAX_TELEGRAM_DELAY_MINUTES)
        ).apply()
    }

    fun telegramTripEndDelaySeconds(): Int {
        return prefs.getInt(KEY_TELEGRAM_TRIP_END_DELAY_SECONDS, DEFAULT_TELEGRAM_TRIP_END_DELAY_SECONDS)
            .coerceIn(MIN_TELEGRAM_TRIP_END_DELAY_SECONDS, MAX_TELEGRAM_TRIP_END_DELAY_SECONDS)
    }

    fun setTelegramTripEndDelaySeconds(value: Int) {
        prefs.edit().putInt(
            KEY_TELEGRAM_TRIP_END_DELAY_SECONDS,
            value.coerceIn(MIN_TELEGRAM_TRIP_END_DELAY_SECONDS, MAX_TELEGRAM_TRIP_END_DELAY_SECONDS)
        ).apply()
    }

    fun telegramConnectionStatus(): String = prefs.getString(KEY_TELEGRAM_CONNECTION_STATUS, "not_tested")
        ?: "not_tested"

    fun telegramConnectionMessage(): String? = prefs.getString(KEY_TELEGRAM_CONNECTION_MESSAGE, null)

    fun setTelegramConnectionStatus(status: String, message: String?) {
        prefs.edit().apply {
            putString(KEY_TELEGRAM_CONNECTION_STATUS, status)
            if (message == null) remove(KEY_TELEGRAM_CONNECTION_MESSAGE)
            else putString(KEY_TELEGRAM_CONNECTION_MESSAGE, message.take(300))
        }.apply()
    }

    fun telegramLegacyMigrationRequired(): Boolean =
        prefs.getBoolean(KEY_TELEGRAM_LEGACY_MIGRATION_REQUIRED, false)

    fun setTelegramLegacyMigrationRequired(required: Boolean): Boolean = prefs.edit().apply {
        if (required) putBoolean(KEY_TELEGRAM_LEGACY_MIGRATION_REQUIRED, true)
        else remove(KEY_TELEGRAM_LEGACY_MIGRATION_REQUIRED)
    }.commit()

    fun archiveStorageLimitGb(): Int = prefs.getInt(KEY_ARCHIVE_STORAGE_LIMIT_GB, DEFAULT_ARCHIVE_STORAGE_LIMIT_GB)
        .coerceIn(MIN_ARCHIVE_STORAGE_LIMIT_GB, MAX_ARCHIVE_STORAGE_LIMIT_GB)

    fun setArchiveStorageLimitGb(value: Int) {
        val safeValue = value.coerceIn(MIN_ARCHIVE_STORAGE_LIMIT_GB, MAX_ARCHIVE_STORAGE_LIMIT_GB)
        prefs.edit().putInt(KEY_ARCHIVE_STORAGE_LIMIT_GB, safeValue).apply()
        recordEvent(
            category = "archive_storage_limit_changed",
            message = "Archive storage limit changed",
            detail = "limit_gb=$safeValue"
        )
    }

    fun archiveStorageJobStatus(): ArchiveStorageJobStatus {
        return ArchiveStorageSettingsStore.readJobStatus(prefs)
    }

    fun archiveStorageItemsRead(): ArchiveStorageItemsRead = ArchiveStorageSettingsStore.readItems(prefs)

    fun archiveStorageItems(): List<ArchiveStorageItemState> = archiveStorageItemsRead().requireItems()

    fun archiveStorageAuditOperationId(): String? =
        ArchiveStorageSettingsStore.pendingAuditOperationId(prefs)

    fun beginArchiveStorageOperation(operationId: String, status: ArchiveStorageJobStatus): Boolean =
        ArchiveStorageSettingsStore.beginOperation(prefs, operationId, status)

    fun publishArchiveStorageProgress(
        operationId: String,
        status: ArchiveStorageJobStatus,
        itemState: ArchiveStorageItemState? = null
    ): Boolean = ArchiveStorageSettingsStore.publishProgress(prefs, operationId, status, itemState)

    fun queueArchiveStorageItems(
        operationId: String,
        archiveIds: Collection<String>,
        mode: ArchiveStorageJobMode = ArchiveStorageJobMode.COMPRESS
    ): Boolean = ArchiveStorageSettingsStore.queueItems(prefs, operationId, archiveIds, mode)

    fun reconcileArchiveStorageItems(
        operationId: String,
        reconciliation: com.bydcollector.collector.maintenance.ArchiveStorageItemsReconciliation
    ): Boolean = ArchiveStorageSettingsStore.reconcileItems(prefs, operationId, reconciliation)

    fun deferArchiveStorageAudit(operationId: String, archiveIds: Collection<String>): String =
        ArchiveStorageSettingsStore.deferAudit(prefs, operationId, archiveIds)

    fun finishArchiveStorageOperation(operationId: String, status: ArchiveStorageJobStatus): Boolean =
        ArchiveStorageSettingsStore.finishOperation(prefs, operationId, status)

    fun clearArchiveStorageJobStatus(operationId: String): Boolean =
        ArchiveStorageSettingsStore.clearJobStatus(prefs, operationId)

    fun recoverArchiveStorageAfterProcessRestart(operationId: String): String? =
        ArchiveStorageSettingsStore.recoverAfterProcessRestart(prefs, operationId)

    fun prepareArchiveStorageRetryMetadata(nowMs: Long): List<ArchiveStorageItemState> =
        ArchiveStorageSettingsStore.prepareRetryMetadata(prefs, nowMs)

    fun hasUnfinishedArchiveStorageWork(): Boolean {
        val items = archiveStorageItems()
        return archiveStorageJobStatus().running || items.any { it.phase.inProgress }
    }

    fun nextAutomaticArchiveStorageRetryAtMs(nowMs: Long, rawArchiveIds: Set<String>): Long? =
        prepareArchiveStorageRetryMetadata(nowMs)
            .asSequence()
            .filter { it.archiveId in rawArchiveIds && it.automaticRetryAtMs != null }
            .filter { it.phase == ArchiveStorageItemPhase.FAILED &&
                it.operationMode == ArchiveStorageJobMode.COMPRESS &&
                it.automaticRetryCount < ArchiveStorageRetryPolicy.MAX_AUTOMATIC_RETRIES }
            .mapNotNull(ArchiveStorageItemState::automaticRetryAtMs)
            .minOrNull()

    fun claimAutomaticArchiveStorageRetries(
        operationId: String,
        archiveIds: Collection<String>,
        nowMs: Long
    ): Set<String> {
        if (archiveRetryBlocked()) return emptySet()
        return ArchiveStorageSettingsStore.claimRetries(prefs, operationId, archiveIds, nowMs, manual = false)
    }

    fun claimManualArchiveStorageRetries(
        operationId: String,
        archiveIds: Collection<String>,
        nowMs: Long
    ): Set<String> {
        if (archiveRetryBlocked()) return emptySet()
        return ArchiveStorageSettingsStore.claimRetries(prefs, operationId, archiveIds, nowMs, manual = true)
    }

    private fun archiveRetryBlocked(): Boolean =
        isUserShutdownRequested() || CollectorService.isMaintenanceRunningInProcess() || DatabaseMaintenanceService.isRunning() ||
            isDbMaintenanceRunning(appContext) || storageCutoverJournal() != null

    fun dbMaintenanceStatus(): DbMaintenanceRuntimeStatus {
        return DbMaintenanceRuntimeStatus(
            operation = DbMaintenanceOperation.fromKey(prefs.getString(KEY_DB_MAINTENANCE_OPERATION, null)),
            running = prefs.getBoolean(KEY_DB_MAINTENANCE_RUNNING, false),
            completed = prefs.getBoolean(KEY_DB_MAINTENANCE_COMPLETED, false),
            stepIndex = prefs.getInt(KEY_DB_MAINTENANCE_STEP_INDEX, 0),
            stepCount = prefs.getInt(KEY_DB_MAINTENANCE_STEP_COUNT, 0),
            messageUk = prefs.getString(KEY_DB_MAINTENANCE_MESSAGE_UK, "") ?: "",
            messageEn = prefs.getString(KEY_DB_MAINTENANCE_MESSAGE_EN, "") ?: "",
            error = prefs.getString(KEY_DB_MAINTENANCE_ERROR, null),
            warning = prefs.getString(KEY_DB_MAINTENANCE_WARNING, null),
            archivePath = prefs.getString(KEY_DB_MAINTENANCE_ARCHIVE_PATH, null),
            startedAtMs = prefs.getLong(KEY_DB_MAINTENANCE_STARTED_AT_MS, 0L),
            updatedAtMs = prefs.getLong(KEY_DB_MAINTENANCE_UPDATED_AT_MS, 0L),
            cancelAvailable = prefs.getBoolean(KEY_DB_MAINTENANCE_CANCEL_AVAILABLE, false)
        )
    }

    fun setDbMaintenanceStatus(status: DbMaintenanceRuntimeStatus, synchronous: Boolean = false): Boolean {
        val previous = dbMaintenanceStatus()
        val now = System.currentTimeMillis()
        val startedAt = when {
            status.startedAtMs > 0L -> status.startedAtMs
            previous.running && previous.operation == status.operation && previous.startedAtMs > 0L -> previous.startedAtMs
            status.running -> now
            else -> 0L
        }
        val editor = prefs.edit().apply {
            status.operation?.let { putString(KEY_DB_MAINTENANCE_OPERATION, it.key) }
                ?: remove(KEY_DB_MAINTENANCE_OPERATION)
            putBoolean(KEY_DB_MAINTENANCE_RUNNING, status.running)
            putBoolean(KEY_DB_MAINTENANCE_COMPLETED, status.completed)
            putInt(KEY_DB_MAINTENANCE_STEP_INDEX, status.stepIndex)
            putInt(KEY_DB_MAINTENANCE_STEP_COUNT, status.stepCount)
            putString(KEY_DB_MAINTENANCE_MESSAGE_UK, status.messageUk)
            putString(KEY_DB_MAINTENANCE_MESSAGE_EN, status.messageEn)
            status.error?.let { putString(KEY_DB_MAINTENANCE_ERROR, it) } ?: remove(KEY_DB_MAINTENANCE_ERROR)
            status.warning?.let { putString(KEY_DB_MAINTENANCE_WARNING, it) } ?: remove(KEY_DB_MAINTENANCE_WARNING)
            status.archivePath?.let { putString(KEY_DB_MAINTENANCE_ARCHIVE_PATH, it) }
                ?: remove(KEY_DB_MAINTENANCE_ARCHIVE_PATH)
            putLong(KEY_DB_MAINTENANCE_STARTED_AT_MS, startedAt)
            putLong(KEY_DB_MAINTENANCE_UPDATED_AT_MS, now)
            putBoolean(KEY_DB_MAINTENANCE_CANCEL_AVAILABLE, status.cancelAvailable)
        }
        return if (synchronous) editor.commit() else {
            editor.apply()
            true
        }
    }

    fun recoverInterruptedDbMaintenanceIfNeeded(source: String): Boolean {
        if (CollectorService.isMaintenanceRunningInProcess() || DatabaseMaintenanceService.isRunning()) return false
        val operationKey = prefs.getString(KEY_DB_MAINTENANCE_OPERATION, null)
        if (prefs.getBoolean(KEY_DB_MAINTENANCE_RUNNING, false) && DbMaintenanceOperation.fromKey(operationKey) == null) {
            clearDbMaintenanceStatus(synchronous = true)
            recordEvent(
                category = "database_maintenance_unknown_cleared",
                message = "Unknown database maintenance state cleared",
                detail = "source=$source operation=$operationKey"
            )
            return true
        }
        val status = dbMaintenanceStatus()
        val operation = status.operation ?: return false
        if (!status.running) return false
        val now = System.currentTimeMillis()
        if (status.updatedAtMs > 0L && now - status.updatedAtMs < DB_MAINTENANCE_RECOVERY_GRACE_MS) {
            return false
        }
        setDbMaintenanceStatus(
            status.copy(
                running = false,
                completed = false,
                stepCount = status.stepCount.takeIf { it > 0 } ?: operation.stepsUk.size,
                error = "Interrupted before completion"
            ),
            synchronous = true
        )
        recordEvent(
            category = "database_maintenance_interrupted",
            message = "Database maintenance interrupted before completion",
            detail = "source=$source operation=${operation.key} step=${status.stepIndex}/${status.stepCount} updated_at_ms=${status.updatedAtMs}"
        )
        return true
    }

    fun clearDbMaintenanceStatus(synchronous: Boolean = false) {
        val editor = prefs.edit()
            .remove(KEY_DB_MAINTENANCE_OPERATION)
            .remove(KEY_DB_MAINTENANCE_RUNNING)
            .remove(KEY_DB_MAINTENANCE_COMPLETED)
            .remove(KEY_DB_MAINTENANCE_STEP_INDEX)
            .remove(KEY_DB_MAINTENANCE_STEP_COUNT)
            .remove(KEY_DB_MAINTENANCE_MESSAGE_UK)
            .remove(KEY_DB_MAINTENANCE_MESSAGE_EN)
            .remove(KEY_DB_MAINTENANCE_ERROR)
            .remove(KEY_DB_MAINTENANCE_WARNING)
            .remove(KEY_DB_MAINTENANCE_ARCHIVE_PATH)
            .remove(KEY_DB_MAINTENANCE_STARTED_AT_MS)
            .remove(KEY_DB_MAINTENANCE_UPDATED_AT_MS)
            .remove(KEY_DB_MAINTENANCE_CANCEL_AVAILABLE)
        if (synchronous) editor.commit() else editor.apply()
    }

    fun mainStorageCutoverDeferredReason(): String? =
        prefs.getString(KEY_MAIN_STORAGE_CUTOVER_DEFERRED_REASON, null)

    fun mainStorageCutoverError(): String? =
        prefs.getString(KEY_MAIN_STORAGE_CUTOVER_ERROR, null)

    fun deferMainStorageCutover(reason: String) {
        prefs.edit()
            .putString(KEY_MAIN_STORAGE_CUTOVER_DEFERRED_REASON, reason)
            .remove(KEY_MAIN_STORAGE_CUTOVER_ERROR)
            .commit()
    }

    fun setMainStorageCutoverError(error: String?) {
        prefs.edit().apply {
            error?.let { putString(KEY_MAIN_STORAGE_CUTOVER_ERROR, it) }
                ?: remove(KEY_MAIN_STORAGE_CUTOVER_ERROR)
        }.commit()
    }

    fun clearMainStorageCutoverStatus() {
        prefs.edit()
            .remove(KEY_MAIN_STORAGE_CUTOVER_DEFERRED_REASON)
            .remove(KEY_MAIN_STORAGE_CUTOVER_ERROR)
            .commit()
    }

    fun debugStorageCutoverError(): String? =
        prefs.getString(KEY_DEBUG_STORAGE_CUTOVER_ERROR, null)

    fun setDebugStorageCutoverError(error: String?) {
        prefs.edit().apply {
            error?.let { putString(KEY_DEBUG_STORAGE_CUTOVER_ERROR, it) }
                ?: remove(KEY_DEBUG_STORAGE_CUTOVER_ERROR)
        }.commit()
    }

    fun storageCutoverJournal(): StorageCutoverJournal? = readStorageCutoverJournal(prefs)

    private fun readStorageCutoverJournal(prefs: SharedPreferences): StorageCutoverJournal? {
        val journalKeys = listOf(
            KEY_STORAGE_CUTOVER_JOURNAL_FAMILY,
            KEY_STORAGE_CUTOVER_JOURNAL_ARCHIVE_PATH,
            KEY_STORAGE_CUTOVER_JOURNAL_PHASE,
            KEY_STORAGE_CUTOVER_JOURNAL_SOURCE_FORMAT,
            KEY_STORAGE_CUTOVER_JOURNAL_SOURCE_NAMES,
            KEY_STORAGE_CUTOVER_JOURNAL_SOURCE_DATABASE_NAME,
            KEY_STORAGE_CUTOVER_JOURNAL_TARGET_DATABASE_NAME,
            KEY_STORAGE_CUTOVER_JOURNAL_PENDING_ENERGY_COUNT,
            KEY_STORAGE_CUTOVER_JOURNAL_MAIN_GENERATION
        )
        if (runCatching { journalKeys.none(prefs::contains) }.getOrDefault(false)) return null
        fun journalString(key: String): String? = runCatching { prefs.getString(key, null) }.getOrNull()
        val family = journalString(KEY_STORAGE_CUTOVER_JOURNAL_FAMILY).orEmpty()
        val phase = journalString(KEY_STORAGE_CUTOVER_JOURNAL_PHASE).orEmpty()
        val sourceFormat = journalString(KEY_STORAGE_CUTOVER_JOURNAL_SOURCE_FORMAT)
            ?.let { runCatching { StorageFormat.valueOf(it) }.getOrNull() }
            ?: StorageFormat.UNKNOWN
        return StorageCutoverJournal(
            family = family,
            archivePath = journalString(KEY_STORAGE_CUTOVER_JOURNAL_ARCHIVE_PATH),
            phase = phase,
            sourceFormat = sourceFormat,
            manual = runCatching { prefs.getBoolean(KEY_STORAGE_CUTOVER_JOURNAL_MANUAL, false) }
                .getOrDefault(false),
            sourceNames = runCatching {
                prefs.getStringSet(KEY_STORAGE_CUTOVER_JOURNAL_SOURCE_NAMES, emptySet())
                    .orEmpty()
                    .filter(String::isNotBlank)
                    .toSet()
            }.getOrDefault(emptySet()),
            sourceDatabaseName = journalString(KEY_STORAGE_CUTOVER_JOURNAL_SOURCE_DATABASE_NAME).orEmpty(),
            targetDatabaseName = journalString(KEY_STORAGE_CUTOVER_JOURNAL_TARGET_DATABASE_NAME).orEmpty(),
            pendingEnergyCount = runCatching { prefs.getLong(KEY_STORAGE_CUTOVER_JOURNAL_PENDING_ENERGY_COUNT, 0L) }
                .getOrDefault(Long.MIN_VALUE),
            sourceMainGeneration = journalString(KEY_STORAGE_CUTOVER_JOURNAL_MAIN_GENERATION)
        )
    }

    fun setStorageCutoverJournal(journal: StorageCutoverJournal): Boolean =
        prefs.edit().apply {
            putString(KEY_STORAGE_CUTOVER_JOURNAL_FAMILY, journal.family)
            putString(KEY_STORAGE_CUTOVER_JOURNAL_PHASE, journal.phase)
            putString(KEY_STORAGE_CUTOVER_JOURNAL_SOURCE_FORMAT, journal.sourceFormat.name)
            putBoolean(KEY_STORAGE_CUTOVER_JOURNAL_MANUAL, journal.manual)
            putStringSet(KEY_STORAGE_CUTOVER_JOURNAL_SOURCE_NAMES, journal.sourceNames.toSet())
            putString(KEY_STORAGE_CUTOVER_JOURNAL_SOURCE_DATABASE_NAME, journal.sourceDatabaseName)
            putString(KEY_STORAGE_CUTOVER_JOURNAL_TARGET_DATABASE_NAME, journal.targetDatabaseName)
            putLong(KEY_STORAGE_CUTOVER_JOURNAL_PENDING_ENERGY_COUNT, journal.pendingEnergyCount)
            putString(KEY_STORAGE_CUTOVER_JOURNAL_MAIN_GENERATION, journal.sourceMainGeneration)
            journal.archivePath?.let { putString(KEY_STORAGE_CUTOVER_JOURNAL_ARCHIVE_PATH, it) }
                ?: remove(KEY_STORAGE_CUTOVER_JOURNAL_ARCHIVE_PATH)
        }.commit()

    fun archivedMainGenerations(): Set<String> = prefs.getStringSet(KEY_ARCHIVED_MAIN_GENERATIONS, emptySet()).orEmpty()

    fun clearStorageCutoverJournal(completedMainGeneration: String? = null): Boolean =
        prefs.edit().apply {
            if (!completedMainGeneration.isNullOrBlank()) {
                putStringSet(KEY_ARCHIVED_MAIN_GENERATIONS, archivedMainGenerations() + completedMainGeneration)
            }
        }
            .remove(KEY_STORAGE_CUTOVER_JOURNAL_MAIN_GENERATION)
            .remove(KEY_STORAGE_CUTOVER_JOURNAL_FAMILY)
            .remove(KEY_STORAGE_CUTOVER_JOURNAL_ARCHIVE_PATH)
            .remove(KEY_STORAGE_CUTOVER_JOURNAL_PHASE)
            .remove(KEY_STORAGE_CUTOVER_JOURNAL_SOURCE_FORMAT)
            .remove(KEY_STORAGE_CUTOVER_JOURNAL_MANUAL)
            .remove(KEY_STORAGE_CUTOVER_JOURNAL_SOURCE_NAMES)
            .remove(KEY_STORAGE_CUTOVER_JOURNAL_SOURCE_DATABASE_NAME)
            .remove(KEY_STORAGE_CUTOVER_JOURNAL_TARGET_DATABASE_NAME)
            .remove(KEY_STORAGE_CUTOVER_JOURNAL_PENDING_ENERGY_COUNT)
            .commit()

    fun isCutoverArchiveStoragePending(): Boolean =
        prefs.getBoolean(KEY_STORAGE_CUTOVER_ARCHIVE_PENDING, false)

    fun setCutoverArchiveStoragePending(pending: Boolean) {
        check(prefs.edit().putBoolean(KEY_STORAGE_CUTOVER_ARCHIVE_PENDING, pending).commit()) {
            "Cannot persist archive-storage cutover state"
        }
    }

    fun influxHost(): String = prefs.getString(KEY_INFLUX_HOST, "") ?: ""

    fun setInfluxHost(host: String) {
        prefs.edit().putString(KEY_INFLUX_HOST, host.trim()).apply()
    }

    fun influxPort(): Int = prefs.getInt(KEY_INFLUX_PORT, InfluxConfig.DEFAULT_PORT)

    fun setInfluxPort(port: Int) {
        prefs.edit().putInt(KEY_INFLUX_PORT, port).apply()
    }

    fun influxAlternativeHost(): String? {
        return prefs.getString(KEY_INFLUX_ALTERNATIVE_HOST, null)
            ?.trim()
            ?.takeIf { it.isNotBlank() }
    }

    fun setInfluxAlternativeHost(host: String?) {
        prefs.edit().apply {
            if (host.isNullOrBlank()) remove(KEY_INFLUX_ALTERNATIVE_HOST)
            else putString(KEY_INFLUX_ALTERNATIVE_HOST, host.trim())
        }.apply()
    }

    fun influxAlternativePort(): Int? {
        if (!prefs.contains(KEY_INFLUX_ALTERNATIVE_PORT)) return null
        return prefs.getInt(KEY_INFLUX_ALTERNATIVE_PORT, 0)
    }

    fun setInfluxAlternativePort(port: Int?) {
        prefs.edit().apply {
            if (port == null) remove(KEY_INFLUX_ALTERNATIVE_PORT)
            else putInt(KEY_INFLUX_ALTERNATIVE_PORT, port)
        }.apply()
    }

    fun influxDatabase(): String {
        return prefs.getString(KEY_INFLUX_DATABASE, InfluxConfig.DEFAULT_DATABASE)
            ?.ifBlank { InfluxConfig.DEFAULT_DATABASE }
            ?: InfluxConfig.DEFAULT_DATABASE
    }

    fun setInfluxDatabase(database: String) {
        prefs.edit().putString(KEY_INFLUX_DATABASE, database.ifBlank { InfluxConfig.DEFAULT_DATABASE }).apply()
    }

    fun influxUsername(): String = secretValue(SECRET_INFLUX_USERNAME)

    fun setInfluxUsername(username: String): Boolean =
        writeSecret(SECRET_INFLUX_USERNAME, username, KEY_INFLUX_USERNAME, KEY_INFLUX_ENABLED)

    fun influxPassword(): String = secretValue(SECRET_INFLUX_PASSWORD)

    fun setInfluxPassword(password: String): Boolean =
        writeSecret(SECRET_INFLUX_PASSWORD, password, KEY_INFLUX_PASSWORD, KEY_INFLUX_ENABLED)

    fun influxMeasurement(): String {
        return prefs.getString(KEY_INFLUX_MEASUREMENT, InfluxConfig.DEFAULT_MEASUREMENT)
            ?.ifBlank { InfluxConfig.DEFAULT_MEASUREMENT }
            ?: InfluxConfig.DEFAULT_MEASUREMENT
    }

    fun setInfluxMeasurement(measurement: String) {
        prefs.edit().putString(KEY_INFLUX_MEASUREMENT, measurement.ifBlank { InfluxConfig.DEFAULT_MEASUREMENT }).apply()
    }

    fun influxVehicleId(): String {
        val vehicleId = prefs.getString(KEY_INFLUX_VEHICLE_ID, InfluxConfig.DEFAULT_VEHICLE_ID)
            ?: InfluxConfig.DEFAULT_VEHICLE_ID
        return if (vehicleId.isBlank() && InfluxConfig.isValidVehicleId(vehicleId)) {
            InfluxConfig.DEFAULT_VEHICLE_ID
        } else {
            vehicleId
        }
    }

    fun setInfluxVehicleId(vehicleId: String) {
        val stored = if (vehicleId.isBlank() && InfluxConfig.isValidVehicleId(vehicleId)) {
            InfluxConfig.DEFAULT_VEHICLE_ID
        } else {
            vehicleId
        }
        prefs.edit().putString(KEY_INFLUX_VEHICLE_ID, stored).apply()
    }

    fun influxEnabledCategories(): Set<String> {
        return prefs.getStringSet(KEY_INFLUX_CATEGORIES, HaIntegrationCategories.defaults)
            ?.toSet()
            ?: HaIntegrationCategories.defaults
    }

    fun effectiveInfluxCategories(): Set<String> {
        return if (isHaSharedCategoriesEnabled()) mqttEnabledCategories() else influxEnabledCategories()
    }

    fun setInfluxCategoryEnabled(category: String, enabled: Boolean) {
        val categories = influxEnabledCategories().toMutableSet()
        if (enabled) {
            categories.add(category)
        } else {
            categories.remove(category)
        }
        prefs.edit().putStringSet(KEY_INFLUX_CATEGORIES, categories).apply()
    }

    fun keepAliveConfig(): KeepAliveConfig {
        //groups radio/service recovery toggles for foreground-service reconciliation
        return KeepAliveConfig(
            keepWifi = isKeepWifiEnabled(),
            keepMobileData = isKeepMobileDataEnabled(),
            keepApn3 = isApn3Enabled(),
            keepBluetooth = isKeepBluetoothEnabled(),
            recoverCollectorService = isRecoverCollectorServiceEnabled(),
            keepUsb = isKeepUsbEnabled(),
            screenOffAfterRecovery = isScreenOffAfterRecoveryEnabled(),
            wakeDiscoveryRequest = prefs.getLong(com.bydcollector.collector.keepalive.WakeDiscoveryRequest.KEY, 0L)
        )
    }

    fun isApn3Enabled(): Boolean = cellularMode(prefs) == CELLULAR_APN3

    fun isKeepWifiEnabled(): Boolean = wifiEnabled(prefs)

    fun isKeepMobileDataEnabled(): Boolean = cellularMode(prefs) == CELLULAR_APN2

    fun isScreenOffAfterRecoveryEnabled(): Boolean = prefs.getBoolean(KEY_SCREEN_OFF_AFTER_RECOVERY, true)

    fun setScreenOffAfterRecoveryEnabled(enabled: Boolean) {
        check(prefs.edit().putBoolean(KEY_SCREEN_OFF_AFTER_RECOVERY, enabled).commit()) {
            "Screen-off after recovery setting was not persisted"
        }
        recordEvent("screen_off_after_recovery_changed", "Screen-off after recovery enabled=$enabled")
    }

    internal fun apn3Request(): Long = prefs.getLong(KEY_APN3_REQUEST, 0L)

    fun wakeDiscoveryStatus(): String = if (isApn3Enabled()) {
        "apn3_" + com.bydcollector.collector.apn3.Apn3Client.statusFor(apn3Request())
    } else com.bydcollector.collector.keepalive.WakeDiscoveryStatus.cached(prefs, isKeepMobileDataEnabled())

    fun hasPendingWifiPolicy(): Boolean = !isUserShutdownRequested() &&
        com.bydcollector.collector.keepalive.WifiPolicyState(prefs).needsWork(isKeepWifiEnabled())

    fun setWifiRecoveryEnabled(enabled: Boolean) = changeConnectivity(enabled, null)

    fun setCellularRecoveryMode(mode: Int) = changeConnectivity(null, mode)

    fun setConnectivityRecoveryEnabled(enabled: Boolean) =
        changeConnectivity(enabled, if (enabled) CELLULAR_APN2 else CELLULAR_OFF)

    private fun changeConnectivity(wifi: Boolean?, mode: Int?) {
        synchronized(com.bydcollector.collector.keepalive.WifiPolicyState.LOCK) {
            val edit = prefs.edit()
            if (wifi != null) edit.putBoolean(KEY_KEEP_WIFI, wifi)
            if (mode != null) {
                require(mode in CELLULAR_OFF..CELLULAR_APN3)
                edit.putInt(KEY_CELLULAR_MODE, mode)
            }
            // The owner resolves the untouched half against its latest snapshot, including old combined settings.
            if (!com.bydcollector.collector.BuildConfig.RUNTIME_CLIENT) stageConnectivity(prefs, edit, wifi, mode)
            check(edit.commit()) { "Connectivity recovery setting was not persisted" }
        }
        recordEvent("connectivity_recovery_changed", "wifi=$wifi cellularMode=$mode")
    }

    fun isKeepBluetoothEnabled(): Boolean = prefs.getBoolean(KEY_KEEP_BLUETOOTH, false)

    fun setKeepBluetoothEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_KEEP_BLUETOOTH, enabled).apply()
        recordEvent(
            category = if (enabled) "keep_alive_bluetooth_enabled" else "keep_alive_bluetooth_disabled",
            message = "Bluetooth recovery ${if (enabled) "enabled" else "disabled"}"
        )
    }

    fun isRecoverCollectorServiceEnabled(): Boolean = prefs.getBoolean(KEY_RECOVER_COLLECTOR_SERVICE, false)

    fun isKeepUsbEnabled(): Boolean = prefs.getBoolean(KEY_KEEP_USB, false)

    fun setKeepUsbEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_KEEP_USB, enabled).apply()
        recordEvent(
            category = if (enabled) "keep_alive_usb_enabled" else "keep_alive_usb_disabled",
            message = "USB recovery ${if (enabled) "enabled" else "disabled"}"
        )
    }

    fun setRecoverCollectorServiceEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_RECOVER_COLLECTOR_SERVICE, enabled).apply()
        recordEvent(
            category = if (enabled) "keep_alive_collector_recovery_enabled" else "keep_alive_collector_recovery_disabled",
            message = "Collector service recovery ${if (enabled) "enabled" else "disabled"}"
        )
    }

    private fun recordEvent(category: String, message: String, detail: String? = null) {
        val eventStore = store ?: return
        dispatchOperationalEvent(eventExecutor) {
            eventStore.recordEvent(category, message, detail)
        }
    }

    private fun secretValue(name: String): String = secretStore.read(name).orEmpty()

    private fun writeSecret(
        name: String,
        value: String,
        legacyPreferenceKey: String? = null,
        integrationEnabledKey: String? = null
    ): Boolean {
        val written = try {
            if (value.isBlank()) secretStore.clear(name)
            else secretStore.write(name, value) && secretStore.read(name) == value
        } catch (error: com.bydcollector.collector.security.SecretAccessException) {
            recordEvent("keystore_secret_write_failed", "Credential write deferred; existing data retained", error.diagnostic)
            false
        }
        val editor = prefs.edit()
        if (written) legacyPreferenceKey?.let(editor::remove)
        editor.commit()
        if (!written) {
            recordEvent(
                category = "keystore_secret_write_failed",
                message = "Credential could not be stored in Android Keystore",
                detail = "secret=$name"
            )
        }
        return written
    }

    private fun migrateLegacySecret(preferenceKey: String, secretName: String, integrationEnabledKey: String) {
        if (!prefs.contains(preferenceKey)) return
        val legacyResult = runCatching { prefs.getString(preferenceKey, null) }
        val legacy = legacyResult.getOrNull()
        val migrated = try {
            val existing = secretStore.read(secretName)
            when {
                !existing.isNullOrBlank() -> true
                legacyResult.isFailure -> false
                legacy.isNullOrBlank() -> true
                else -> secretStore.write(secretName, legacy) && secretStore.read(secretName) == legacy
            }
        } catch (error: com.bydcollector.collector.security.SecretAccessException) {
            recordEvent("keystore_secret_migration_failed", "Credential migration deferred; source retained", error.diagnostic)
            false
        }
        if (migrated) prefs.edit().remove(preferenceKey).commit()
        if (!migrated) {
            recordEvent(
                category = "keystore_secret_migration_failed",
                message = "Legacy credential migration deferred; source and enabled state retained",
                detail = "secret=$secretName"
            )
        }
    }

    private fun migrateTripEndDelayToSeconds() {
        if (prefs.contains(KEY_TELEGRAM_TRIP_END_DELAY_SECONDS)) {
            if (prefs.contains(KEY_TELEGRAM_TRIP_END_DELAY)) {
                prefs.edit().remove(KEY_TELEGRAM_TRIP_END_DELAY).commit()
            }
            return
        }
        if (!prefs.contains(KEY_TELEGRAM_TRIP_END_DELAY)) return
        val legacyMinutes = runCatching {
            prefs.getInt(KEY_TELEGRAM_TRIP_END_DELAY, DEFAULT_TELEGRAM_UNAVAILABLE_DELAY)
        }.getOrDefault(DEFAULT_TELEGRAM_UNAVAILABLE_DELAY)
        val seconds = legacyTripDelaySeconds(legacyMinutes)
        prefs.edit()
            .putInt(KEY_TELEGRAM_TRIP_END_DELAY_SECONDS, seconds)
            .remove(KEY_TELEGRAM_TRIP_END_DELAY)
            .commit()
    }

    private fun migrateLegacyLocationCategories() {
        val mqttLegacy = prefs.getBooleanOrNull(KEY_MQTT_LOCATION)
        val influxLegacy = prefs.getBooleanOrNull(KEY_INFLUX_LOCATION)
        if (mqttLegacy == null && influxLegacy == null) return

        val migrated = migrateLegacyLocationCategories(
            mqttCategories = mqttEnabledCategories(),
            influxCategories = influxEnabledCategories(),
            sharedCategories = isHaSharedCategoriesEnabled(),
            mqttLocation = mqttLegacy,
            influxLocation = influxLegacy
        )
        prefs.edit().apply {
            putStringSet(KEY_MQTT_CATEGORIES, migrated.mqttCategories)
            putStringSet(KEY_INFLUX_CATEGORIES, migrated.influxCategories)
            putBoolean(KEY_HA_SHARED_CATEGORIES, migrated.sharedCategories)
            remove(KEY_MQTT_LOCATION)
            remove(KEY_INFLUX_LOCATION)
        }.commit()
    }

    private fun migrateTelegramBuiltInTemplates() = migrateTelegramBuiltInTemplates(prefs)

    companion object {
        private const val KEY_TASK_REMOVED_BOOT = "task_removed_boot_id"
        private const val KEY_TASK_REMOVED_MAIN = "task_removed_main"
        private const val KEY_TASK_REMOVED_DEBUG = "task_removed_secondary"
        private const val KEY_TASK_REMOVED_MQTT = "task_removed_mqtt"
        private const val KEY_TASK_REMOVED_INFLUX = "task_removed_influx"
        private const val KEY_TASK_REMOVED_POWER = "task_removed_power_on"

        internal fun rememberTaskRemoval(
            prefs: SharedPreferences, bootId: String, demand: RuntimeDemand, powerOn: Boolean?
        ): Boolean = prefs.edit().apply {
            putString(KEY_TASK_REMOVED_BOOT, bootId)
            putBoolean(KEY_TASK_REMOVED_MAIN, demand.main)
            putBoolean(KEY_TASK_REMOVED_DEBUG, demand.debug)
            putBoolean(KEY_TASK_REMOVED_MQTT, demand.mqtt)
            putBoolean(KEY_TASK_REMOVED_INFLUX, demand.influx)
            if (powerOn == null) remove(KEY_TASK_REMOVED_POWER) else putBoolean(KEY_TASK_REMOVED_POWER, powerOn)
        }.commit()

        internal fun taskRemovalDemand(prefs: SharedPreferences, bootId: String): RuntimeDemand {
            if (prefs.getBoolean(KEY_USER_SHUTDOWN, false) || bootId.isBlank() ||
                prefs.getString(KEY_TASK_REMOVED_BOOT, null) != bootId
            ) return RuntimeDemand()
            fun active(saved: String, enabled: String, stopped: String) =
                prefs.getBoolean(saved, false) && prefs.getBoolean(enabled, false) && !prefs.getBoolean(stopped, false)
            return RuntimeDemand(
                main = active(KEY_TASK_REMOVED_MAIN, KEY_POLLING_ENABLED, KEY_MAIN_MANUAL_STOP),
                debug = active(KEY_TASK_REMOVED_DEBUG, KEY_DEBUG_POLLING_ENABLED, KEY_DEBUG_MANUAL_STOP),
                mqtt = active(KEY_TASK_REMOVED_MQTT, KEY_MQTT_ENABLED, KEY_MQTT_MANUAL_STOP),
                influx = active(KEY_TASK_REMOVED_INFLUX, KEY_INFLUX_ENABLED, KEY_INFLUX_MANUAL_STOP)
            )
        }

        /** Ordinary cold starts follow AutoStart; a removed task may resume work in the same boot. */
        fun resetCollectionAfterProcessDeath(context: Context) {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val resumed = taskRemovalDemand(prefs, LivePollSource.liveBootId)
            HaRunSession.process.restoreAfterTaskRemoval(
                resumed.mqtt, resumed.influx,
                if (resumed.mqtt || resumed.influx) {
                    if (prefs.contains(KEY_TASK_REMOVED_POWER)) prefs.getBoolean(KEY_TASK_REMOVED_POWER, false) else null
                } else null
            )
            resetCollectionAfterProcessDeath(prefs, LivePollSource.liveBootId)
        }

        internal fun resetCollectionAfterProcessDeath(prefs: SharedPreferences, bootId: String = "") {
            val resumed = taskRemovalDemand(prefs, bootId)
            val allowed = !prefs.getBoolean(KEY_USER_SHUTDOWN, false)
            val main = allowed && (prefs.getBoolean(KEY_AUTO_START, false) || resumed.main) &&
                !prefs.getBoolean(KEY_MAIN_MANUAL_STOP, false)
            val secondary = allowed && (prefs.getBoolean(KEY_DEBUG_AUTO_START, false) || resumed.debug) &&
                !prefs.getBoolean(KEY_DEBUG_MANUAL_STOP, false)
            if (prefs.getBoolean(KEY_POLLING_ENABLED, false) != main ||
                prefs.getBoolean(KEY_DEBUG_POLLING_ENABLED, false) != secondary
            ) {
                prefs.edit().putBoolean(KEY_POLLING_ENABLED, main)
                    .putBoolean(KEY_DEBUG_POLLING_ENABLED, secondary).apply()
            }
        }

        internal fun migrateTelegramBuiltInTemplates(prefs: SharedPreferences) {
            val editor = prefs.edit()
            var changed = false
            val tripMigrationDone = prefs.getBoolean(KEY_TELEGRAM_TRIP_SUMMARY_MIGRATION_DONE, false)
            if (!tripMigrationDone) {
                val tripKey = "$KEY_TELEGRAM_TEMPLATE_PREFIX${TelegramEventType.TRIP_SUMMARY.key}"
                val saved = runCatching { prefs.getString(tripKey, null) }.getOrNull()
                if (saved != null && TelegramBuiltInTemplates.isKnownBuiltIn(TelegramEventType.TRIP_SUMMARY, saved)) {
                    editor.remove(tripKey)
                    changed = true
                }
                editor.putBoolean(KEY_TELEGRAM_TRIP_SUMMARY_MIGRATION_DONE, true)
                changed = true
            }

            if (!prefs.getBoolean(KEY_TELEGRAM_CHARGED_TO_100_MIGRATION_DONE, false)) {
                val chargedKey = "$KEY_TELEGRAM_TEMPLATE_PREFIX${TelegramEventType.CHARGED_TO_100.key}"
                val saved = runCatching { prefs.getString(chargedKey, null) }.getOrNull()
                if (saved != null && TelegramBuiltInTemplates.isKnownBuiltIn(TelegramEventType.CHARGED_TO_100, saved)) {
                    editor.remove(chargedKey)
                    changed = true
                }
                editor.putBoolean(KEY_TELEGRAM_CHARGED_TO_100_MIGRATION_DONE, true)
                changed = true
            }

            if (!prefs.getBoolean(KEY_TELEGRAM_BUILTIN_DEFAULTS_MIGRATION_DONE, false)) {
                TelegramEventType.entries.forEach { event ->
                    val key = "$KEY_TELEGRAM_TEMPLATE_PREFIX${event.key}"
                    val saved = runCatching { prefs.getString(key, null) }.getOrNull()
                    if (saved != null && TelegramBuiltInTemplates.isKnownBuiltIn(event.key, saved)) {
                        editor.remove(key)
                        changed = true
                    }
                }
                editor.putBoolean(KEY_TELEGRAM_BUILTIN_DEFAULTS_MIGRATION_DONE, true)
                changed = true
            }
            if (changed) editor.commit()
        }

        const val PREFS_NAME = "collector_settings"
        const val KEY_AUTO_START = "autoStart"
        const val KEY_USER_SHUTDOWN = "userShutdown"
        const val KEY_USER_SHUTDOWN_PHASE = "userShutdownPhase"
        const val KEY_USER_SHUTDOWN_TOKEN = "userShutdownToken"
        const val KEY_USER_SHUTDOWN_DETAIL = "userShutdownDetail"
        const val KEY_SHUTDOWN_LISTENER_PREVIOUS_STATE = "shutdownListenerPreviousState"
        const val SHUTDOWN_PHASE_IDLE = "idle"
        const val SHUTDOWN_PHASE_STOPPING = "stopping"
        const val SHUTDOWN_PHASE_HANDOFF = "handoff"
        const val SHUTDOWN_PHASE_ERROR = "error"
        const val KEY_MAIN_MANUAL_STOP = "mainManualStop"
        const val KEY_DEBUG_MANUAL_STOP = "debugManualStop"
        const val KEY_MQTT_MANUAL_STOP = "mqttManualStop"
        const val KEY_INFLUX_MANUAL_STOP = "influxManualStop"
        const val KEY_POLLING_ENABLED = "pollingEnabled"
        const val KEY_DEBUG_POLLING_ENABLED = "debugPollingEnabled"
        const val KEY_HELPER_REPLACEMENT_PENDING = "helperReplacementPending"
        const val KEY_HELPER_CONFIRMED_UPDATE_TIME_MS = "helperConfirmedUpdateTimeMs"
        const val KEY_KEEP_ALIVE_LAUNCH_SOURCE_DIR = "keepAliveLaunchSourceDir"
        const val KEY_KEEP_ALIVE_LAUNCH_UPDATE_TIME_MS = "keepAliveLaunchUpdateTimeMs"
        const val KEY_DEBUG_AUTO_START = "debugAutoStart"
        const val KEY_USE_AUX_SUPPLY = "useAuxSupplyVoltage"
        const val CELLULAR_OFF = 0
        const val CELLULAR_APN2 = 1
        const val CELLULAR_APN3 = 2

        internal fun wifiEnabled(prefs: SharedPreferences): Boolean =
            prefs.getBoolean(KEY_KEEP_WIFI, false) ||
                (!prefs.contains(KEY_CELLULAR_MODE) && prefs.getBoolean(KEY_KEEP_MOBILE_DATA, false))

        internal fun cellularMode(prefs: SharedPreferences): Int =
            if (prefs.contains(KEY_CELLULAR_MODE)) prefs.getInt(KEY_CELLULAR_MODE, CELLULAR_OFF)
            else if (wifiEnabled(prefs)) CELLULAR_APN2 else CELLULAR_OFF

        internal fun stageConnectivity(prefs: SharedPreferences, edit: SharedPreferences.Editor,
                                       wifi: Boolean?, mode: Int?) {
            val useWifi = wifi ?: wifiEnabled(prefs)
            val selected = mode ?: cellularMode(prefs)
            require(selected in CELLULAR_OFF..CELLULAR_APN3)
            val apn2 = selected == CELLULAR_APN2
            // The service may see only the final setting after a quick APN3 → APN2 → APN3.
            if (selected == CELLULAR_APN3 && cellularMode(prefs) != CELLULAR_APN3) {
                edit.putLong(KEY_APN3_REQUEST, Math.addExact(prefs.getLong(KEY_APN3_REQUEST, 0L), 1L))
            }
            edit.putBoolean(KEY_KEEP_WIFI, useWifi).putInt(KEY_CELLULAR_MODE, selected)
                .putBoolean(KEY_KEEP_MOBILE_DATA, apn2)
            com.bydcollector.collector.keepalive.WifiPolicyState.stageToggle(prefs, edit, useWifi)
            com.bydcollector.collector.keepalive.WakeDiscoveryRequest.stage(prefs, edit, apn2)
        }

        private const val KEY_APN3_REQUEST = "apn3DiscoveryRequest"
        const val KEY_CELLULAR_MODE = "cellularRecoveryMode"
        const val KEY_KEEP_WIFI = "keepWifi"
        const val KEY_KEEP_MOBILE_DATA = "keepMobileData"
        const val KEY_SCREEN_OFF_AFTER_RECOVERY = "screenOffAfterRecovery"
        const val KEY_KEEP_BLUETOOTH = "keepBluetooth"
        const val KEY_KEEP_USB = "keepUsb"
        const val KEY_RECOVER_COLLECTOR_SERVICE = "recoverCollectorService"
        const val KEY_MQTT_ENABLED = "mqttEnabled"
        const val KEY_MQTT_AUTO_START = "mqttAutoStart"
        const val KEY_MQTT_HOST = "mqttHost"
        const val KEY_MQTT_PORT = "mqttPort"
        const val KEY_MQTT_ALTERNATIVE_HOST = "mqttAlternativeHost"
        const val KEY_MQTT_ALTERNATIVE_PORT = "mqttAlternativePort"
        const val KEY_MQTT_USERNAME = "mqttUsername"
        const val KEY_MQTT_PASSWORD = "mqttPassword"
        const val KEY_MQTT_CLIENT_ID = "mqttClientId"
        const val KEY_MQTT_TOPIC_PREFIX = "mqttTopicPrefix"
        const val KEY_MQTT_DISCOVERY_PREFIX = "mqttDiscoveryPrefix"
        const val KEY_MQTT_DEVICE_ID = "mqttDeviceId"
        const val KEY_MQTT_DEVICE_IDENTIFIER = "mqttDeviceIdentifier"
        const val KEY_MQTT_DEVICE_NAME = "mqttDeviceName"
        const val KEY_MQTT_DEVICE_MODEL = "mqttDeviceModel"
        const val KEY_MQTT_CATEGORIES = "mqttCategories"
        const val KEY_MQTT_LOCATION = "mqttLocation"
        const val KEY_INFLUX_ENABLED = "influxEnabled"
        const val KEY_INFLUX_AUTO_START = "influxAutoStart"
        const val KEY_HA_SHARED_CATEGORIES = "haSharedCategories"
        const val KEY_INFLUX_HOST = "influxHost"
        const val KEY_INFLUX_PORT = "influxPort"
        const val KEY_INFLUX_ALTERNATIVE_HOST = "influxAlternativeHost"
        const val KEY_INFLUX_ALTERNATIVE_PORT = "influxAlternativePort"
        const val KEY_INFLUX_DATABASE = "influxDatabase"
        const val KEY_INFLUX_USERNAME = "influxUsername"
        const val KEY_INFLUX_PASSWORD = "influxPassword"
        const val KEY_INFLUX_MEASUREMENT = "influxMeasurement"
        const val KEY_INFLUX_VEHICLE_ID = "influxVehicleId"
        const val KEY_INFLUX_CATEGORIES = "influxCategories"
        const val KEY_INFLUX_LOCATION = "influxLocation"
        const val KEY_TELEGRAM_COMMANDS_ENABLED = "telegramCommandsEnabled"
        const val KEY_TELEGRAM_ENABLED = "telegramEnabled"
        const val KEY_TELEGRAM_CHAT_ID = "telegramChatId"
        const val KEY_TELEGRAM_EVENT_PREFIX = "telegramEvent."
        const val KEY_TELEGRAM_TEMPLATE_PREFIX = "telegramTemplate."
        const val KEY_TELEGRAM_TRIP_TEMPLATE_LIMIT_STATE = "telegramTripTemplateLimitState"
        private const val KEY_TELEGRAM_TRIP_TEMPLATE_LIMIT_REVISION = "telegramTripTemplateLimitRevision"
        const val KEY_TELEGRAM_TRIP_SUMMARY_MIGRATION_DONE = "telegramTripSummaryMigrationDone"
        const val KEY_TELEGRAM_BUILTIN_DEFAULTS_MIGRATION_DONE = "telegramBuiltInDefaultsMigrationDone"
        const val KEY_TELEGRAM_CHARGED_TO_100_MIGRATION_DONE = "telegramChargedTo100MigrationDone"
        const val KEY_TELEGRAM_CHARGE_STEP = "telegramChargeStep"
        const val KEY_TELEGRAM_AC_ETA = "telegramAcEtaSelection"
        const val KEY_TELEGRAM_DC_ETA = "telegramDcEtaSelection"
        const val KEY_TELEGRAM_LOW_VOLTAGE = "telegramLowVoltage"
        const val KEY_TELEGRAM_UNAVAILABLE_DELAY = "telegramUnavailableDelay"
        const val KEY_TELEGRAM_TRIP_END_DELAY = "telegramTripEndDelay"
        const val KEY_TELEGRAM_TRIP_END_DELAY_SECONDS = "telegramTripEndDelaySeconds"
        const val KEY_TELEGRAM_CONNECTION_STATUS = "telegramConnectionStatus"
        const val KEY_TELEGRAM_CONNECTION_MESSAGE = "telegramConnectionMessage"
        const val KEY_TELEGRAM_LEGACY_MIGRATION_REQUIRED = "telegramLegacyMigrationRequired"
        const val KEY_TELEGRAM_SEND_LOCATION = "telegramSendLocation"
        const val KEY_TELEGRAM_NAVIGATOR_MASK = "telegramNavigatorMask"
        const val KEY_UI_LANGUAGE_CODE = "uiLanguageCode"
        const val KEY_TRIP_HISTORY = "tripHistory"
        const val KEY_TRIP_SPEED_GREEN = "tripSpeedGreen"
        const val KEY_TRIP_SPEED_YELLOW = "tripSpeedYellow"
        const val KEY_TRIP_CONSUMPTION_GREEN = "tripConsumptionGreen"
        const val KEY_TRIP_CONSUMPTION_YELLOW = "tripConsumptionYellow"
        const val SECRET_MQTT_USERNAME = "mqtt.username"
        const val SECRET_MQTT_PASSWORD = "mqtt.password"
        const val SECRET_INFLUX_USERNAME = "influx.username"
        const val SECRET_INFLUX_PASSWORD = "influx.password"

        private val TELEGRAM_TRIP_TEMPLATE_LIMIT_LOCK = Any()
        const val SECRET_TELEGRAM_BOT_TOKEN = "telegram.bot_token"
        const val KEY_UPDATE_AUTO_CHECK = "updateAutoCheck"
        const val KEY_UPDATE_HINT_ENABLED = "updateHintEnabled"
        const val KEY_TAILSCALE_ACTIVATION = "tailscaleActivation"
        const val KEY_TAILSCALE_ACTIVATION_LAST_ATTEMPT_AT_MS = "tailscaleActivationLastAttemptAtMs"
        const val KEY_ARCHIVE_STORAGE_LIMIT_GB = "archiveStorageLimitGb"
        const val KEY_ARCHIVE_STORAGE_JOB_MODE = "archiveStorageJobMode"
        const val KEY_ARCHIVE_STORAGE_JOB_RUNNING = "archiveStorageJobRunning"
        const val KEY_ARCHIVE_STORAGE_JOB_STEP_INDEX = "archiveStorageJobStepIndex"
        const val KEY_ARCHIVE_STORAGE_JOB_STEP_COUNT = "archiveStorageJobStepCount"
        const val KEY_ARCHIVE_STORAGE_JOB_MESSAGE_UK = "archiveStorageJobMessageUk"
        const val KEY_ARCHIVE_STORAGE_JOB_MESSAGE_EN = "archiveStorageJobMessageEn"
        const val KEY_ARCHIVE_STORAGE_JOB_ITEM_ID = "archiveStorageJobItemId"
        const val KEY_ARCHIVE_STORAGE_JOB_OPERATION_ID = "archiveStorageJobOperationId"
        const val KEY_ARCHIVE_STORAGE_JOB_PHASE = "archiveStorageJobPhase"
        const val KEY_ARCHIVE_STORAGE_JOB_ERROR = "archiveStorageJobError"
        const val KEY_ARCHIVE_STORAGE_JOB_ERROR_DETAIL = "archiveStorageJobErrorDetail"
        const val KEY_ARCHIVE_STORAGE_JOB_UPDATED_AT_MS = "archiveStorageJobUpdatedAtMs"
        const val KEY_ARCHIVE_STORAGE_ITEM_STATES = "archiveStorageItemStates"
        const val KEY_ARCHIVE_STORAGE_AUDIT_PENDING_OPERATION_ID = "archiveStorageAuditPendingOperationId"
        const val KEY_DB_MAINTENANCE_OPERATION = "dbMaintenanceOperation"
        const val KEY_DB_MAINTENANCE_RUNNING = "dbMaintenanceRunning"
        const val KEY_DB_MAINTENANCE_COMPLETED = "dbMaintenanceCompleted"
        const val KEY_DB_MAINTENANCE_STEP_INDEX = "dbMaintenanceStepIndex"
        const val KEY_DB_MAINTENANCE_STEP_COUNT = "dbMaintenanceStepCount"
        const val KEY_DB_MAINTENANCE_MESSAGE_UK = "dbMaintenanceMessageUk"
        const val KEY_DB_MAINTENANCE_MESSAGE_EN = "dbMaintenanceMessageEn"
        const val KEY_DB_MAINTENANCE_ERROR = "dbMaintenanceError"
        const val KEY_DB_MAINTENANCE_WARNING = "dbMaintenanceWarning"
        const val KEY_DB_MAINTENANCE_ARCHIVE_PATH = "dbMaintenanceArchivePath"
        const val KEY_DB_MAINTENANCE_STARTED_AT_MS = "dbMaintenanceStartedAtMs"
        const val KEY_DB_MAINTENANCE_UPDATED_AT_MS = "dbMaintenanceUpdatedAtMs"
        const val KEY_DB_MAINTENANCE_CANCEL_AVAILABLE = "dbMaintenanceCancelAvailable"
        const val KEY_MAIN_STORAGE_CUTOVER_DEFERRED_REASON = "mainStorageCutoverDeferredReason"
        const val KEY_MAIN_STORAGE_CUTOVER_ERROR = "mainStorageCutoverError"
        const val KEY_DEBUG_STORAGE_CUTOVER_ERROR = "debugStorageCutoverError"
        const val KEY_STORAGE_CUTOVER_JOURNAL_FAMILY = "storageCutoverJournalFamily"
        const val KEY_STORAGE_CUTOVER_JOURNAL_ARCHIVE_PATH = "storageCutoverJournalArchivePath"
        const val KEY_STORAGE_CUTOVER_JOURNAL_PHASE = "storageCutoverJournalPhase"
        const val KEY_STORAGE_CUTOVER_JOURNAL_SOURCE_FORMAT = "storageCutoverJournalSourceFormat"
        const val KEY_STORAGE_CUTOVER_JOURNAL_MANUAL = "storageCutoverJournalManual"
        const val KEY_STORAGE_CUTOVER_JOURNAL_SOURCE_NAMES = "storageCutoverJournalSourceNames"
        const val KEY_STORAGE_CUTOVER_JOURNAL_SOURCE_DATABASE_NAME = "storageCutoverJournalSourceDatabaseName"
        const val KEY_STORAGE_CUTOVER_JOURNAL_TARGET_DATABASE_NAME = "storageCutoverJournalTargetDatabaseName"
        const val KEY_STORAGE_CUTOVER_JOURNAL_PENDING_ENERGY_COUNT = "storageCutoverJournalPendingEnergyCount"
        private const val KEY_STORAGE_CUTOVER_JOURNAL_MAIN_GENERATION = "storageCutoverJournalMainGeneration"
        private const val KEY_ARCHIVED_MAIN_GENERATIONS = "archivedMainGenerations"
        const val KEY_STORAGE_CUTOVER_ARCHIVE_PENDING = "storageCutoverArchivePending"
        const val DB_MAINTENANCE_RECOVERY_GRACE_MS = 15_000L
        const val DEFAULT_ARCHIVE_STORAGE_LIMIT_GB = 2
        const val MIN_ARCHIVE_STORAGE_LIMIT_GB = 1
        const val MAX_ARCHIVE_STORAGE_LIMIT_GB = 10
        const val DEFAULT_MQTT_PORT = 1883
        const val DEFAULT_TELEGRAM_CHARGE_STEP = 5
        const val DEFAULT_TELEGRAM_NAVIGATOR_MASK = TelegramNavigatorMask.NONE
        const val DEFAULT_UI_LANGUAGE_CODE = "uk"
        const val MIN_TELEGRAM_CHARGE_STEP = 1
        const val MAX_TELEGRAM_CHARGE_STEP = 99
        const val DEFAULT_TELEGRAM_LOW_VOLTAGE = 12.5f
        const val MIN_TELEGRAM_LOW_VOLTAGE = 9.0f
        const val MAX_TELEGRAM_LOW_VOLTAGE = 15.0f
        const val DEFAULT_TELEGRAM_UNAVAILABLE_DELAY = 1
        const val DEFAULT_TELEGRAM_TRIP_END_DELAY_SECONDS = 10
        const val DEFAULT_TRIP_SPEED_GREEN = 90
        const val DEFAULT_TRIP_SPEED_YELLOW = 30
        const val DEFAULT_TRIP_CONSUMPTION_GREEN = 15
        const val DEFAULT_TRIP_CONSUMPTION_YELLOW = 20
        const val MIN_TELEGRAM_TRIP_END_DELAY_SECONDS = 5
        const val MAX_TELEGRAM_TRIP_END_DELAY_SECONDS = 300
        const val MIN_TELEGRAM_DELAY_MINUTES = 1
        const val MAX_TELEGRAM_DELAY_MINUTES = 60
        const val AUTO_START_ENABLED_UK = "Автозапуск активовано"
        const val AUTO_START_DISABLED_UK = "Автозапуск деактивовано"

        internal fun migrateLegacyLocationCategories(
            mqttCategories: Set<String>,
            influxCategories: Set<String>,
            sharedCategories: Boolean,
            mqttLocation: Boolean?,
            influxLocation: Boolean?
        ): LegacyLocationMigration {
            if (mqttLocation == null && influxLocation == null) {
                return LegacyLocationMigration(mqttCategories, influxCategories, sharedCategories)
            }
            val resolvedMqtt = mqttLocation ?: false
            val resolvedInflux = influxLocation ?: false
            val splitSharedSelection = sharedCategories && resolvedMqtt != resolvedInflux
            val mqtt = mqttCategories.toMutableSet()
            val influx = if (splitSharedSelection) {
                mqttCategories.toMutableSet()
            } else {
                influxCategories.toMutableSet()
            }
            if (resolvedMqtt) mqtt.add("location") else mqtt.remove("location")
            if (resolvedInflux) influx.add("location") else influx.remove("location")
            val preserveShared = sharedCategories && resolvedMqtt == resolvedInflux
            return LegacyLocationMigration(mqtt, influx, preserveShared)
        }

        private fun SharedPreferences.getBooleanOrNull(key: String): Boolean? {
            if (!contains(key)) return null
            return runCatching { getBoolean(key, false) }.getOrNull()
        }

        internal fun legacyTripDelaySeconds(minutes: Int): Int {
            return (minutes.toLong() * 60L)
                .coerceIn(
                    MIN_TELEGRAM_TRIP_END_DELAY_SECONDS.toLong(),
                    MAX_TELEGRAM_TRIP_END_DELAY_SECONDS.toLong()
                )
                .toInt()
        }

        fun isDbMaintenanceRunning(context: Context): Boolean {
            val prefs = com.bydcollector.collector.runtime.RuntimePreferences.get(context)
            val operation = DbMaintenanceOperation.fromKey(prefs.getString(KEY_DB_MAINTENANCE_OPERATION, null))
            return operation != null && prefs.getBoolean(KEY_DB_MAINTENANCE_RUNNING, false)
        }
    }
}

/** SharedPreferences-backed archive state. Mutations are owner checked under one process lock. */
internal object ArchiveStorageSettingsStore {
    private const val MAX_ERROR_LENGTH = 512
    private val lock = Any()

    fun readJobStatus(prefs: SharedPreferences): ArchiveStorageJobStatus {
        val mode = prefs.getString(CollectorSettings.KEY_ARCHIVE_STORAGE_JOB_MODE, null)
            ?.let { runCatching { ArchiveStorageJobMode.valueOf(it) }.getOrNull() }
        val phase = prefs.getString(CollectorSettings.KEY_ARCHIVE_STORAGE_JOB_PHASE, null)
            ?.let { runCatching { ArchiveStorageItemPhase.valueOf(it) }.getOrNull() }
        return ArchiveStorageJobStatus(
            mode = mode,
            running = prefs.getBoolean(CollectorSettings.KEY_ARCHIVE_STORAGE_JOB_RUNNING, false),
            stepIndex = prefs.getInt(CollectorSettings.KEY_ARCHIVE_STORAGE_JOB_STEP_INDEX, 0),
            stepCount = prefs.getInt(CollectorSettings.KEY_ARCHIVE_STORAGE_JOB_STEP_COUNT, 0),
            messageUk = prefs.getString(CollectorSettings.KEY_ARCHIVE_STORAGE_JOB_MESSAGE_UK, "") ?: "",
            messageEn = prefs.getString(CollectorSettings.KEY_ARCHIVE_STORAGE_JOB_MESSAGE_EN, "") ?: "",
            itemId = prefs.getString(CollectorSettings.KEY_ARCHIVE_STORAGE_JOB_ITEM_ID, null),
            operationId = prefs.getString(CollectorSettings.KEY_ARCHIVE_STORAGE_JOB_OPERATION_ID, null),
            phase = phase,
            error = prefs.getString(CollectorSettings.KEY_ARCHIVE_STORAGE_JOB_ERROR, null),
            errorDetail = prefs.getString(CollectorSettings.KEY_ARCHIVE_STORAGE_JOB_ERROR_DETAIL, null),
            updatedAtMs = prefs.getLong(CollectorSettings.KEY_ARCHIVE_STORAGE_JOB_UPDATED_AT_MS, 0L)
        )
    }

    fun readItems(prefs: SharedPreferences): ArchiveStorageItemsRead = synchronized(lock) {
        val key = CollectorSettings.KEY_ARCHIVE_STORAGE_ITEM_STATES
        if (!prefs.contains(key)) return@synchronized ArchiveStorageItemsRead.Missing
        val raw = prefs.all[key]
        if (raw !is String) {
            return@synchronized ArchiveStorageItemsRead.Corrupt(
                raw,
                IllegalStateException("$key must contain a String; found ${raw?.javaClass?.name ?: "null"}")
            )
        }
        try {
            ArchiveStorageItemsRead.Valid(decodeItems(raw))
        } catch (error: Exception) {
            ArchiveStorageItemsRead.Corrupt(raw, error)
        }
    }

    fun prepareRetryMetadata(prefs: SharedPreferences, nowMs: Long): List<ArchiveStorageItemState> = synchronized(lock) {
        require(nowMs >= 0L)
        val items = readItemsForWrite(prefs)
        val job = readJobStatus(prefs)
        var changed = false
        val normalized = items.values.map { state ->
            if (state.phase != ArchiveStorageItemPhase.FAILED) return@map state
            val matchingJob = job.takeIf {
                it.operationId == state.operationId && it.itemId == state.archiveId &&
                    it.phase == ArchiveStorageItemPhase.FAILED
            }
            val mode = state.operationMode ?: matchingJob?.mode
            val retryAt = state.automaticRetryAtMs
                ?: ArchiveStorageRetryPolicy.deadlineAfterFailure(
                    state.completedAtMs ?: state.updatedAtMs,
                    state.automaticRetryCount
                )
            val normalizedState = state.copy(
                operationMode = mode,
                automaticRetryAtMs = retryAt.takeIf {
                    state.automaticRetryCount < ArchiveStorageRetryPolicy.MAX_AUTOMATIC_RETRIES
                }
            )
            if (normalizedState != state) changed = true
            normalizedState
        }
        if (changed) {
            check(prefs.edit()
                .putString(CollectorSettings.KEY_ARCHIVE_STORAGE_ITEM_STATES, encodeItems(normalized))
                .commit()) { "Could not persist archive retry metadata" }
        }
        normalized
    }

    fun claimRetries(
        prefs: SharedPreferences,
        operationId: String,
        archiveIds: Collection<String>,
        nowMs: Long,
        manual: Boolean
    ): Set<String> = synchronized(lock) {
        require(nowMs >= 0L)
        val job = readJobStatus(prefs)
        if (!job.running || job.operationId != operationId) return@synchronized emptySet()
        val items = readItemsForWrite(prefs)
        val claimed = linkedSetOf<String>()
        archiveIds.asSequence().filter(::isRecognizedArchiveId).distinct().forEach { archiveId ->
            val state = items[archiveId] ?: return@forEach
            val eligible = if (manual) {
                state.phase == ArchiveStorageItemPhase.FAILED &&
                    (state.operationMode == null || state.operationMode == ArchiveStorageJobMode.COMPRESS)
            } else {
                ArchiveStorageRetryPolicy.isAutomaticRetryDue(state, nowMs)
            }
            if (!eligible) return@forEach
            items[archiveId] = state.copy(
                operationId = operationId,
                phase = ArchiveStorageItemPhase.QUEUED,
                startedAtMs = nowMs,
                updatedAtMs = nowMs,
                completedAtMs = null,
                error = null,
                operationMode = ArchiveStorageJobMode.COMPRESS,
                automaticRetryCount = state.automaticRetryCount + if (manual) 0 else 1,
                automaticRetryAtMs = null
            )
            claimed += archiveId
        }
        if (claimed.isNotEmpty()) {
            check(prefs.edit()
                .putString(CollectorSettings.KEY_ARCHIVE_STORAGE_ITEM_STATES, encodeItems(items.values))
                .commit()) { "Could not persist archive retry claim" }
        }
        claimed
    }

    private fun readItemsForWrite(prefs: SharedPreferences): LinkedHashMap<String, ArchiveStorageItemState> =
        readItems(prefs).requireItems().associateByTo(linkedMapOf(), ArchiveStorageItemState::archiveId)

    fun pendingAuditOperationId(prefs: SharedPreferences): String? =
        prefs.getString(CollectorSettings.KEY_ARCHIVE_STORAGE_AUDIT_PENDING_OPERATION_ID, null)

    fun beginOperation(
        prefs: SharedPreferences,
        operationId: String,
        status: ArchiveStorageJobStatus
    ): Boolean = synchronized(lock) {
        val current = readJobStatus(prefs)
        if (current.running && current.operationId != operationId) return@synchronized false
        val editor = prefs.edit()
        writeJobStatus(
            editor,
            status.copy(
                running = true,
                operationId = operationId,
                error = null,
                updatedAtMs = status.updatedAtMs.takeIf { it > 0L } ?: System.currentTimeMillis()
            ),
            operationId
        )
        if (pendingAuditOperationId(prefs) == operationId) {
            editor.remove(CollectorSettings.KEY_ARCHIVE_STORAGE_AUDIT_PENDING_OPERATION_ID)
        }
        editor.commit()
    }

    fun publishProgress(
        prefs: SharedPreferences,
        operationId: String,
        status: ArchiveStorageJobStatus,
        itemState: ArchiveStorageItemState?
    ): Boolean = synchronized(lock) {
        val current = readJobStatus(prefs)
        if (current.operationId != operationId || !current.running) return@synchronized false
        val now = status.updatedAtMs.takeIf { it > 0L } ?: System.currentTimeMillis()
        val items = if (itemState != null && isRecognizedArchiveId(itemState.archiveId)) {
            readItemsForWrite(prefs)
        } else null
        val editor = prefs.edit()
        writeJobStatus(editor, status.copy(running = true, operationId = operationId, updatedAtMs = now), operationId)
        if (itemState != null && items != null) {
            val previous = items[itemState.archiveId]
            val sameOwner = previous?.operationId == operationId
            val terminal = itemState.phase == ArchiveStorageItemPhase.READY ||
                itemState.phase == ArchiveStorageItemPhase.FAILED ||
                itemState.phase == ArchiveStorageItemPhase.DELETED
            val mode = status.mode ?: previous?.operationMode ?: itemState.operationMode
            val retryCount = if (terminal && itemState.phase in setOf(
                    ArchiveStorageItemPhase.READY,
                    ArchiveStorageItemPhase.DELETED
                )) 0 else previous?.automaticRetryCount ?: itemState.automaticRetryCount
            items[itemState.archiveId] = itemState.copy(
                operationId = operationId,
                startedAtMs = previous?.startedAtMs?.takeIf { sameOwner } ?: now,
                updatedAtMs = now,
                completedAtMs = if (terminal) now else null,
                error = itemState.error?.take(MAX_ERROR_LENGTH),
                operationMode = mode,
                automaticRetryCount = retryCount,
                automaticRetryAtMs = if (itemState.phase == ArchiveStorageItemPhase.FAILED &&
                    mode == ArchiveStorageJobMode.COMPRESS
                ) {
                    ArchiveStorageRetryPolicy.deadlineAfterFailure(now, retryCount)
                } else null
            )
            editor.putString(CollectorSettings.KEY_ARCHIVE_STORAGE_ITEM_STATES, encodeItems(items.values))
        }
        editor.commit()
    }

    fun queueItems(
        prefs: SharedPreferences,
        operationId: String,
        archiveIds: Collection<String>,
        mode: ArchiveStorageJobMode
    ): Boolean = synchronized(lock) {
        val current = readJobStatus(prefs)
        if (current.operationId != operationId || !current.running) return@synchronized false
        val now = System.currentTimeMillis()
        val items = readItemsForWrite(prefs)
        archiveIds.filter(::isRecognizedArchiveId).distinct().forEach { archiveId ->
            val previous = items[archiveId]
            val previousPhase = previous?.phase
            if (previous?.operationId != operationId || previousPhase == null || previousPhase !in setOf(
                    ArchiveStorageItemPhase.QUEUED,
                    ArchiveStorageItemPhase.VERIFYING_DATABASE,
                    ArchiveStorageItemPhase.CREATING_ZIP,
                    ArchiveStorageItemPhase.VERIFYING_ZIP,
                    ArchiveStorageItemPhase.FINALIZING
                )) {
                items[archiveId] = ArchiveStorageItemState(
                    archiveId = archiveId,
                    operationId = operationId,
                    phase = ArchiveStorageItemPhase.QUEUED,
                    startedAtMs = now,
                    updatedAtMs = now,
                    operationMode = previous?.operationMode ?: mode,
                    automaticRetryCount = previous?.automaticRetryCount ?: 0,
                    automaticRetryAtMs = previous?.automaticRetryAtMs
                )
            }
        }
        prefs.edit().putString(CollectorSettings.KEY_ARCHIVE_STORAGE_ITEM_STATES, encodeItems(items.values)).commit()
    }

    fun reconcileItems(
        prefs: SharedPreferences,
        operationId: String,
        reconciliation: com.bydcollector.collector.maintenance.ArchiveStorageItemsReconciliation
    ): Boolean = synchronized(lock) {
        val currentJob = readJobStatus(prefs)
        if (currentJob.operationId != operationId || !currentJob.running || !reconciliation.scanSucceeded) {
            return@synchronized false
        }
        val scanned = reconciliation.itemStates.filter {
            it.archiveId in reconciliation.knownArchiveIds && isRecognizedArchiveId(it.archiveId)
        }.associateBy { it.archiveId }
        val currentItems = readItemsForWrite(prefs)
        val source = reconciliation.sourceItemStates
            ?.associateBy { it.archiveId }
            ?: currentItems
        val merged = linkedMapOf<String, ArchiveStorageItemState>()
        currentItems.forEach { (archiveId, currentState) ->
            val sourceState = source[archiveId]
            if (sourceState == null || currentState != sourceState) {
                // A row added or changed while the filesystem scan ran belongs to newer work.
                merged[archiveId] = currentState
            } else {
                scanned[archiveId]?.let { merged[archiveId] = it }
                // An unchanged source row absent from the successful scan is obsolete and pruned.
            }
        }
        scanned.forEach { (archiveId, state) ->
            if (archiveId !in currentItems) merged[archiveId] = state
        }
        prefs.edit().putString(CollectorSettings.KEY_ARCHIVE_STORAGE_ITEM_STATES, encodeItems(merged.values)).commit()
    }

    fun deferAudit(prefs: SharedPreferences, operationId: String, archiveIds: Collection<String>): String = synchronized(lock) {
        val activeOwner = readJobStatus(prefs).takeIf { it.running }?.operationId
        val selectedId = pendingAuditOperationId(prefs) ?: operationId
        val now = System.currentTimeMillis()
        val items = readItemsForWrite(prefs)
        archiveIds.filter(::isRecognizedArchiveId).distinct().forEach { archiveId ->
            val previous = items[archiveId]
            if (previous?.operationId != activeOwner) {
                val sameDeferredOwner = previous?.operationId == selectedId
                items[archiveId] = ArchiveStorageItemState(
                    archiveId = archiveId,
                    operationId = selectedId,
                    phase = ArchiveStorageItemPhase.QUEUED,
                    startedAtMs = previous?.startedAtMs?.takeIf { sameDeferredOwner } ?: now,
                    updatedAtMs = now
                )
            }
        }
        val persisted = prefs.edit()
            .putString(CollectorSettings.KEY_ARCHIVE_STORAGE_AUDIT_PENDING_OPERATION_ID, selectedId)
            .putString(CollectorSettings.KEY_ARCHIVE_STORAGE_ITEM_STATES, encodeItems(items.values))
            .commit()
        check(persisted) { "Could not persist deferred archive audit" }
        selectedId
    }

    fun finishOperation(
        prefs: SharedPreferences,
        operationId: String,
        status: ArchiveStorageJobStatus
    ): Boolean = synchronized(lock) {
        val current = readJobStatus(prefs)
        if (current.operationId != operationId || !current.running) return@synchronized false
        val editor = prefs.edit()
        writeJobStatus(editor, status.copy(running = false, operationId = operationId), operationId)
        editor.commit()
    }

    fun clearJobStatus(prefs: SharedPreferences, operationId: String): Boolean = synchronized(lock) {
        val current = readJobStatus(prefs)
        if (current.operationId != operationId || !current.running) return@synchronized false
        prefs.edit()
            .remove(CollectorSettings.KEY_ARCHIVE_STORAGE_JOB_MODE)
            .remove(CollectorSettings.KEY_ARCHIVE_STORAGE_JOB_RUNNING)
            .remove(CollectorSettings.KEY_ARCHIVE_STORAGE_JOB_STEP_INDEX)
            .remove(CollectorSettings.KEY_ARCHIVE_STORAGE_JOB_STEP_COUNT)
            .remove(CollectorSettings.KEY_ARCHIVE_STORAGE_JOB_MESSAGE_UK)
            .remove(CollectorSettings.KEY_ARCHIVE_STORAGE_JOB_MESSAGE_EN)
            .remove(CollectorSettings.KEY_ARCHIVE_STORAGE_JOB_ITEM_ID)
            .remove(CollectorSettings.KEY_ARCHIVE_STORAGE_JOB_OPERATION_ID)
            .remove(CollectorSettings.KEY_ARCHIVE_STORAGE_JOB_PHASE)
            .remove(CollectorSettings.KEY_ARCHIVE_STORAGE_JOB_ERROR)
            .remove(CollectorSettings.KEY_ARCHIVE_STORAGE_JOB_ERROR_DETAIL)
            .remove(CollectorSettings.KEY_ARCHIVE_STORAGE_JOB_UPDATED_AT_MS)
            .commit()
    }

    fun recoverAfterProcessRestart(prefs: SharedPreferences, recoveryOperationId: String): String? = synchronized(lock) {
        val status = readJobStatus(prefs)
        val read = readItems(prefs)
        if (read is ArchiveStorageItemsRead.Corrupt) {
            if (status.running) {
                val editor = prefs.edit()
                writeJobStatus(
                    editor,
                    status.copy(
                        running = false,
                        phase = ArchiveStorageItemPhase.FAILED,
                        error = "archive_item_state_unavailable",
                        messageUk = "Неможливо відновити архівну операцію: стан пошкоджено",
                        messageEn = "Could not recover archive operation: item state is corrupt",
                        updatedAtMs = System.currentTimeMillis()
                    ),
                    status.operationId ?: recoveryOperationId
                )
                if (!editor.commit()) {
                    read.error.addSuppressed(IllegalStateException("Could not persist failed archive recovery status"))
                }
            }
            throw ArchiveStorageItemsException(read.raw, read.error)
        }
        val items = read.requireItems()
        val interrupted = status.running || items.any { it.phase.inProgress }
        val pending = pendingAuditOperationId(prefs)
            ?: status.operationId.takeIf { status.running }
            ?: items.firstOrNull { it.phase.inProgress }?.operationId
            ?: recoveryOperationId.takeIf { interrupted }
        val editor = prefs.edit()
        if (status.running) {
            writeJobStatus(
                editor,
                status.copy(
                    running = false,
                    phase = ArchiveStorageItemPhase.FAILED,
                    error = "archive_operation_interrupted:process_restart",
                    messageUk = "Архівну операцію перервано перезапуском",
                    messageEn = "Archive operation interrupted by process restart",
                    updatedAtMs = System.currentTimeMillis()
                ),
                status.operationId ?: recoveryOperationId
            )
        }
        if (pending != null) editor.putString(CollectorSettings.KEY_ARCHIVE_STORAGE_AUDIT_PENDING_OPERATION_ID, pending)
        val saved = editor.commit()
        pending.takeIf { saved }
    }

    private fun writeJobStatus(editor: SharedPreferences.Editor, status: ArchiveStorageJobStatus, operationId: String) {
        editor.apply {
            status.mode?.let { putString(CollectorSettings.KEY_ARCHIVE_STORAGE_JOB_MODE, it.name) }
                ?: remove(CollectorSettings.KEY_ARCHIVE_STORAGE_JOB_MODE)
            putBoolean(CollectorSettings.KEY_ARCHIVE_STORAGE_JOB_RUNNING, status.running)
            putInt(CollectorSettings.KEY_ARCHIVE_STORAGE_JOB_STEP_INDEX, status.stepIndex)
            putInt(CollectorSettings.KEY_ARCHIVE_STORAGE_JOB_STEP_COUNT, status.stepCount)
            putString(CollectorSettings.KEY_ARCHIVE_STORAGE_JOB_MESSAGE_UK, status.messageUk)
            putString(CollectorSettings.KEY_ARCHIVE_STORAGE_JOB_MESSAGE_EN, status.messageEn)
            status.itemId?.let { putString(CollectorSettings.KEY_ARCHIVE_STORAGE_JOB_ITEM_ID, it) }
                ?: remove(CollectorSettings.KEY_ARCHIVE_STORAGE_JOB_ITEM_ID)
            putString(CollectorSettings.KEY_ARCHIVE_STORAGE_JOB_OPERATION_ID, operationId)
            status.phase?.let { putString(CollectorSettings.KEY_ARCHIVE_STORAGE_JOB_PHASE, it.name) }
                ?: remove(CollectorSettings.KEY_ARCHIVE_STORAGE_JOB_PHASE)
            status.error?.let { putString(CollectorSettings.KEY_ARCHIVE_STORAGE_JOB_ERROR, it.take(MAX_ERROR_LENGTH)) }
                ?: remove(CollectorSettings.KEY_ARCHIVE_STORAGE_JOB_ERROR)
            status.errorDetail?.let { putString(CollectorSettings.KEY_ARCHIVE_STORAGE_JOB_ERROR_DETAIL, it) }
                ?: remove(CollectorSettings.KEY_ARCHIVE_STORAGE_JOB_ERROR_DETAIL)
            putLong(
                CollectorSettings.KEY_ARCHIVE_STORAGE_JOB_UPDATED_AT_MS,
                status.updatedAtMs.takeIf { it > 0L } ?: System.currentTimeMillis()
            )
        }
    }

    private fun decodeItems(raw: String): List<ArchiveStorageItemState> {
        val tokener = JSONTokener(raw)
        val root = tokener.nextValue()
        require(root is JSONArray) { "archive item state root must be an array" }
        require(tokener.nextClean() == '\u0000') { "trailing data after archive item state array" }
        val json = root as JSONArray
        val ids = hashSetOf<String>()
        return buildList {
            for (index in 0 until json.length()) {
                val value = json.get(index)
                try {
                    require(value is JSONObject) { "must be an object" }
                    val item = value as JSONObject
                    val archiveId = item.requiredString("archiveId")
                    require(isRecognizedArchiveId(archiveId)) { "archiveId is invalid" }
                    require(ids.add(archiveId)) { "duplicate archiveId" }
                    val operationId = item.requiredString("operationId")
                    require(operationId.isNotBlank()) { "operationId is blank" }
                    val phaseName = item.requiredString("phase")
                    val phase = try {
                        ArchiveStorageItemPhase.valueOf(phaseName)
                    } catch (error: IllegalArgumentException) {
                        throw IllegalArgumentException("phase is invalid", error)
                    }
                    val stepIndex = item.requiredInt("stepIndex")
                    val stepCount = item.requiredInt("stepCount")
                    val startedAtMs = item.requiredLong("startedAtMs")
                    val updatedAtMs = item.requiredLong("updatedAtMs")
                    val completedAtMs = item.nullableLong("completedAtMs")
                    val itemError = item.nullableString("error")
                    val operationMode = item.optionalString("operationMode")?.let { modeName ->
                        try {
                            ArchiveStorageJobMode.valueOf(modeName)
                        } catch (error: IllegalArgumentException) {
                            throw IllegalArgumentException("operationMode is invalid", error)
                        }
                    }
                    val automaticRetryCount = if (item.has("automaticRetryCount")) {
                        item.requiredInt("automaticRetryCount")
                    } else 0
                    val automaticRetryAtMs = item.optionalLong("automaticRetryAtMs")
                    require(stepIndex >= 0 && stepCount >= 0) { "negative step count" }
                    require(startedAtMs >= 0L && updatedAtMs >= 0L && (completedAtMs == null || completedAtMs >= 0L)) {
                        "negative timestamp"
                    }
                    require(automaticRetryCount in 0..ArchiveStorageRetryPolicy.MAX_AUTOMATIC_RETRIES) {
                        "automaticRetryCount is outside supported range"
                    }
                    require(automaticRetryAtMs == null || automaticRetryAtMs >= 0L) { "negative retry timestamp" }
                    require(automaticRetryCount < ArchiveStorageRetryPolicy.MAX_AUTOMATIC_RETRIES || automaticRetryAtMs == null) {
                        "automatic retry deadline exists after retry budget was exhausted"
                    }
                    require(itemError == null || itemError.length <= MAX_ERROR_LENGTH) { "error is too long" }
                    add(
                        ArchiveStorageItemState(
                            archiveId = archiveId,
                            operationId = operationId,
                            phase = phase,
                            stepIndex = stepIndex,
                            stepCount = stepCount,
                            startedAtMs = startedAtMs,
                            updatedAtMs = updatedAtMs,
                            completedAtMs = completedAtMs,
                            error = itemError,
                            errorDetail = item.optionalString("errorDetail"),
                            operationMode = operationMode,
                            automaticRetryCount = automaticRetryCount,
                            automaticRetryAtMs = automaticRetryAtMs
                        )
                    )
                } catch (error: Exception) {
                    throw IllegalArgumentException(
                        "archive item[$index] is invalid: ${error.message ?: error.javaClass.simpleName}",
                        error
                    )
                }
            }
        }
    }

    private fun JSONObject.requiredString(name: String): String {
        require(has(name)) { "missing $name" }
        val value = get(name)
        require(value is String) { "$name must be a string" }
        return value as String
    }

    private fun JSONObject.requiredInt(name: String): Int {
        val value = requiredLong(name)
        require(value in Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong()) { "$name is outside Int range" }
        return value.toInt()
    }

    private fun JSONObject.requiredLong(name: String): Long {
        require(has(name)) { "missing $name" }
        val value = get(name)
        require(value is Number) { "$name must be a number" }
        return try {
            BigDecimal(value.toString()).longValueExact()
        } catch (error: ArithmeticException) {
            throw IllegalArgumentException("$name must be an integer in Long range", error)
        } catch (error: NumberFormatException) {
            throw IllegalArgumentException("$name must be an integer in Long range", error)
        }
    }

    private fun JSONObject.nullableLong(name: String): Long? {
        require(has(name)) { "missing $name" }
        if (get(name) == JSONObject.NULL) return null
        return requiredLong(name)
    }

    private fun JSONObject.nullableString(name: String): String? {
        require(has(name)) { "missing $name" }
        val value = get(name)
        require(value == JSONObject.NULL || value is String) { "$name must be a string or null" }
        return (value as? String)
    }

    private fun JSONObject.optionalString(name: String): String? {
        if (!has(name)) return null
        val value = get(name)
        require(value == JSONObject.NULL || value is String) { "$name must be a string or null" }
        return (value as? String)
    }

    private fun JSONObject.optionalLong(name: String): Long? {
        if (!has(name) || get(name) == JSONObject.NULL) return null
        return requiredLong(name)
    }

    private fun encodeItems(items: Collection<ArchiveStorageItemState>): String = JSONArray().apply {
        items.asSequence()
            .filter { isRecognizedArchiveId(it.archiveId) }
            .sortedBy { it.archiveId }
            .forEach { item ->
                put(
                    JSONObject()
                        .put("archiveId", item.archiveId)
                        .put("operationId", item.operationId)
                        .put("phase", item.phase.name)
                        .put("stepIndex", item.stepIndex)
                        .put("stepCount", item.stepCount)
                        .put("startedAtMs", item.startedAtMs)
                        .put("updatedAtMs", item.updatedAtMs)
                        .put("completedAtMs", item.completedAtMs ?: JSONObject.NULL)
                        .put("error", item.error?.take(MAX_ERROR_LENGTH) ?: JSONObject.NULL)
                        .put("errorDetail", item.errorDetail ?: JSONObject.NULL)
                        .put("operationMode", item.operationMode?.name ?: JSONObject.NULL)
                        .put("automaticRetryCount", item.automaticRetryCount)
                        .put("automaticRetryAtMs", item.automaticRetryAtMs ?: JSONObject.NULL)
                )
            }
    }.toString()

    private fun isRecognizedArchiveId(archiveId: String): Boolean =
        archiveId.isNotBlank() && !archiveId.contains('/') && !archiveId.contains('\\') &&
            !archiveId.contains("..") && !archiveId.endsWith(".zip") && !archiveId.endsWith(".zip.tmp") &&
            (archiveId.startsWith("bydcollector_telemetry_") ||
                archiveId.startsWith("bydcollector_secondary_") ||
                archiveId.startsWith("bydcollector_debug_round_robin_"))
}
