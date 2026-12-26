package com.bydcollector.collector.system

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Environment
import android.provider.Settings
import com.bydcollector.collector.BuildConfig

data class RequiredAccessRow(
    val key: String,
    val label: String,
    val enabled: Boolean,
    val detail: String
)

object RequiredAccessChecker {
    fun check(context: Context): List<RequiredAccessRow> {
        val appContext = context.applicationContext
        val storageEnabled = hasStorageReadAccess(appContext)
        val listenerEnabled = hasNotificationListenerAccess(appContext)
        val storageDetail = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            "MANAGE_EXTERNAL_STORAGE=${if (storageEnabled) "allow" else "deny"}"
        } else {
            "${Manifest.permission.READ_EXTERNAL_STORAGE}=${if (storageEnabled) "granted" else "denied"}"
        }
        return listOf(
            RequiredAccessRow(
                key = "storage",
                label = "Storage access",
                enabled = storageEnabled,
                detail = storageDetail
            ),
            RequiredAccessRow(
                key = "notification_listener",
                label = "Notification listener",
                enabled = listenerEnabled,
                detail = "${notificationListenerComponent(appContext).flattenToString()}=${if (listenerEnabled) "granted" else "denied"}"
            ),
            accessibilityRow(appContext)
        )
    }

    /** Names what the single permissions status hides. */
    fun missingDetail(context: Context): String =
        check(context).filterNot { it.enabled }.joinToString("; ") { it.detail }.ifEmpty { "none" }

    fun hasMissingRequiredAccess(context: Context): Boolean {
        return check(context).any { !it.enabled }
    }

    fun missingShellGrantCommands(context: Context): List<String> {
        val commands = mutableListOf<String>()
        if (!hasStorageReadAccess(context)) {
            commands += if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                "appops set --uid ${BuildConfig.APPLICATION_ID} MANAGE_EXTERNAL_STORAGE allow"
            } else {
                "pm grant ${BuildConfig.APPLICATION_ID} android.permission.READ_EXTERNAL_STORAGE"
            }
        }
        if (!hasNotificationListenerAccess(context)) {
            commands += "cmd notification allow_listener ${notificationListenerComponent(context).flattenToString()}"
        }
        accessibilityGrantCommand(context)?.let { commands += it }
        return commands
    }

    private fun accessibilityRow(context: Context): RequiredAccessRow {
        val service = RecoveryAnchor.ACCESSIBILITY_SERVICE.component(context)
        val list = accessibilityList(context)
        val enabled = list.getOrNull().lists(service)
        val state = when {
            enabled -> "granted"
            list.isFailure -> "unreadable (${list.exceptionOrNull()})"
            accessibilityListWith(list.getOrNull(), service) == null -> "denied, unrecognized list: ${list.getOrNull()?.take(500)}"
            else -> "denied"
        }
        return RequiredAccessRow("accessibility_service", "Accessibility service", enabled, "${service.flattenToString()}=$state")
    }

    /** Android has no command that adds one service. Write only if no other app changed the shared list since the read. */
    private fun accessibilityGrantCommand(context: Context): String? {
        val service = RecoveryAnchor.ACCESSIBILITY_SERVICE.component(context)
        val current = accessibilityList(context).getOrElse { return null }
        if (current.lists(service)) return null
        val updated = accessibilityListWith(current, service) ?: return null
        val setting = Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        return "if [ \"\$(settings get secure $setting)\" = '${current ?: "null"}' ]; " +
            "then settings put secure $setting '$updated'; else echo accessibility_list_changed; false; fi"
    }

    /** Our service goes last, every other entry stays as it was. Null when the text is not a service list. */
    internal fun accessibilityListWith(current: String?, service: ComponentName): String? {
        val list = current?.takeUnless { it == "null" }.orEmpty().removeSuffix(":")
        // DiLink can start the list with a separator, so empty entries are normal.
        val entries = list.split(':').filter { it.isNotEmpty() }
        if (entries.isEmpty()) return service.flattenToString()
        if (entries.any { !SERVICE_ENTRY.matches(it) }) return null
        return "$list:${service.flattenToString()}"
    }

    private fun accessibilityList(context: Context): Result<String?> = runCatching {
        Settings.Secure.getString(context.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
    }

    private fun String?.lists(service: ComponentName): Boolean =
        this?.split(':')?.any { ComponentName.unflattenFromString(it) == service } == true

    private fun hasStorageReadAccess(context: Context): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Environment.isExternalStorageManager()
        } else {
            context.checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED
        }
    }

    private fun hasNotificationListenerAccess(context: Context): Boolean {
        val enabledComponents = runCatching {
            Settings.Secure.getString(
                context.contentResolver,
                ENABLED_NOTIFICATION_LISTENERS
            )
        }.getOrNull() ?: return false
        val required = notificationListenerComponent(context)
        return enabledComponents.split(':').any { ComponentName.unflattenFromString(it) == required }
    }

    private fun notificationListenerComponent(context: Context): ComponentName {
        return ComponentName(context, CollectorNotificationListenerService::class.java)
    }

    private const val ENABLED_NOTIFICATION_LISTENERS = "enabled_notification_listeners"
    private val SERVICE_ENTRY = Regex("[^\\s/']+/[^\\s/']+")
}
