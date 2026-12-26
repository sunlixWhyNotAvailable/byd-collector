package com.bydcollector.collector.system

import android.accessibilityservice.AccessibilityService
import android.content.Intent
import android.view.accessibility.AccessibilityEvent

/**
 * Starts Collector the same way as the notification listener. With the car off, DiLink 5.1 (Android 13) refuses
 * the listener and broadcasts after a reboot but still binds accessibility services. This one requests no events,
 * cannot read the screen and performs no actions.
 *
 * Shutdown needs no extra step here: its force-stop makes Android drop the service from the enabled list. Never disable
 * the component instead, because Android does not notice when a single component is enabled again.
 */
class CollectorAccessibilityService : AccessibilityService() {
    override fun onCreate() {
        super.onCreate()
        RecoveryAnchor.ACCESSIBILITY_SERVICE.created(applicationContext)
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        RecoveryAnchor.ACCESSIBILITY_SERVICE.connected(applicationContext)
    }

    override fun onUnbind(intent: Intent?): Boolean {
        AccessHealthRefreshMonitor.pause(RecoveryAnchor.ACCESSIBILITY_SERVICE)
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        AccessHealthRefreshMonitor.stop(RecoveryAnchor.ACCESSIBILITY_SERVICE)
        super.onDestroy()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit

    override fun onInterrupt() = Unit
}
