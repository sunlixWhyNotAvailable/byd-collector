package com.bydcollector.collector.runtime

import android.app.Application
import org.json.JSONObject
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], application = Application::class)
class OwnerInstallerHandoffTest {
    @Test fun backgroundInstallerNeedsOverlayOnlyFromAndroid10() {
        assertTrue(RuntimeJobsService.ownerInstallerStartAllowed(28, overlayGranted = false))
        assertFalse(RuntimeJobsService.ownerInstallerStartAllowed(29, overlayGranted = false))
        assertTrue(RuntimeJobsService.ownerInstallerStartAllowed(29, overlayGranted = true))
    }

    @Test fun onlyUnclaimedVerifiedDownloadIsHandedOffEvenAfterClose() {
        fun job() = JSONObject().put("kind", "updateDownload").put("status", "complete")
        // Close only hides progress, so a dismissed dialog does not block the installer.
        assertTrue(RuntimeJobsService.ownerInstallerCandidate(job().put("dialogDismissed", true)))
        assertFalse(RuntimeJobsService.ownerInstallerCandidate(job().put("installerClaimed", true)))
        assertFalse(RuntimeJobsService.ownerInstallerCandidate(job().put("presented", true)))
        assertFalse(RuntimeJobsService.ownerInstallerCandidate(job().put("cancelRequested", true)))
        assertFalse(RuntimeJobsService.ownerInstallerCandidate(job().put("targetInstalled", true)))
        assertFalse(RuntimeJobsService.ownerInstallerCandidate(job().put("status", "running")))
        assertFalse(RuntimeJobsService.ownerInstallerCandidate(job().put("kind", "logShare")))
    }
}
