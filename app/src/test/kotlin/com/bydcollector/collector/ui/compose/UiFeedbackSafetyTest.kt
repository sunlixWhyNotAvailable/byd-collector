package com.bydcollector.collector.ui.compose

import java.nio.file.Files
import org.junit.Test
import kotlin.test.*

class UiFeedbackSafetyTest {
    @Test fun actualFileFailureAndLegacyReceiverDiagnosticsNeverBecomeVisibleTechnicalText() {
        val directory = Files.createTempDirectory("collector-ui-feedback")
        try {
            val missing = directory.resolve("private-entry")
            val failure = assertNotNull(runCatching { Files.readAllBytes(missing) }.exceptionOrNull())
            val diagnostic = failure.stackTraceToString()
            val localized = listOf(true, false).associateWith { ukrainian ->
                listOf(operationFailureDetail(ukrainian, diagnostic),
                    assertNotNull(telegramReceiveMessage(ukrainian, diagnostic)),
                    assertNotNull(telegramReceiveMessage(ukrainian, "http:401")),
                    assertNotNull(telegramReceiveMessage(ukrainian, "private_chat_required")))
            }
            localized.values.flatten().forEach { visible ->
                assertFalse(visible.contains(missing.toString()))
                assertFalse(visible.contains(failure.javaClass.name))
                assertFalse(visible.contains("\tat "))
                assertFalse(visible.contains("stage="))
            }
            assertNotEquals(localized.getValue(true), localized.getValue(false))
            assertTrue(diagnostic.contains(missing.toString()), "The original diagnostic remains available to the journal")
            assertNull(telegramReceiveMessage(true, null))
            assertNull(telegramReceiveMessage(false, "receiving"))
        } finally { Files.delete(directory) }
    }
}
