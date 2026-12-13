package com.bydcollector.collector.ui.compose

import com.bydcollector.collector.ha.HaTransferPhase
import com.bydcollector.collector.ui.RuntimeActionStatus
import java.util.Locale

data class HaChannelControls(val start: Boolean, val stop: Boolean, val edit: Boolean)

data class HaChannelDisplay(val text: String, val kind: StatusKind)

object ChannelStatusFormatter {
    fun display(runtime: RuntimeActionStatus?, transfer: HaTransferPhase?, strings: UiStrings): HaChannelDisplay =
        when {
            runtime == null || runtime == RuntimeActionStatus.STOPPED -> HaChannelDisplay(strings.waiting, StatusKind.WAITING)
            runtime == RuntimeActionStatus.STOPPING -> HaChannelDisplay(strings.stopping, StatusKind.WAITING)
            transfer == HaTransferPhase.EXPORTING -> HaChannelDisplay(strings.exporting, StatusKind.OK)
            runtime == RuntimeActionStatus.ERROR || transfer == HaTransferPhase.BACKOFF ->
                HaChannelDisplay(strings.error.lowercase(Locale.getDefault()), StatusKind.ERROR)
            runtime == RuntimeActionStatus.STARTING -> HaChannelDisplay(strings.starting, StatusKind.WAITING)
            else -> HaChannelDisplay(strings.waiting, StatusKind.WAITING)
        }

    fun controls(runtime: RuntimeActionStatus, owned: Boolean, stopping: Boolean, testing: Boolean): HaChannelControls {
        val stoppingNow = stopping || runtime == RuntimeActionStatus.STOPPING
        val active = owned || runtime == RuntimeActionStatus.STARTING || runtime == RuntimeActionStatus.RUNNING
        val idle = !active && !stoppingNow
        return HaChannelControls(start = idle && !testing, stop = active && !stoppingNow, edit = idle && !testing)
    }
}
