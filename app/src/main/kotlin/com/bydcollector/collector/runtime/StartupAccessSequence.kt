package com.bydcollector.collector.runtime

/** One owner-package sequence; optional access advances on denial as well as success. */
internal class StartupAccessSequence(val request: String = "startup") {
    enum class Step { BACKGROUND, ADB, OVERLAY, LOCATION, INSTALL_SOURCE, COMPLETE }

    var step = when (request) {
        "startup", "background" -> Step.BACKGROUND
        "adb" -> Step.ADB
        "overlay" -> Step.OVERLAY
        // Update: APP opens the installer itself, so it needs install-source and background-start access.
        "update" -> Step.INSTALL_SOURCE
        else -> error("Unknown access request: $request")
    }
        private set
    var inFlight = false
        private set

    fun begin(resumed: Boolean, focused: Boolean): Boolean {
        if (!resumed || !focused || inFlight || step == Step.COMPLETE) return false
        inFlight = true
        return true
    }

    fun complete(expected: Step) {
        if (step != expected) return
        inFlight = false
        step = when (request) {
            // Settings screens start only after ADB, so they never interrupt RSA registration.
            "startup" -> when (step) {
                Step.BACKGROUND -> Step.ADB
                Step.ADB -> Step.OVERLAY
                Step.OVERLAY -> Step.INSTALL_SOURCE
                Step.INSTALL_SOURCE -> Step.LOCATION
                Step.LOCATION, Step.COMPLETE -> Step.COMPLETE
            }
            "update" -> if (step == Step.INSTALL_SOURCE) Step.OVERLAY else Step.COMPLETE
            else -> Step.COMPLETE
        }
    }
}
