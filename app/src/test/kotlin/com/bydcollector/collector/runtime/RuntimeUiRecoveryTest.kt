package com.bydcollector.collector.runtime

import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.Signature
import com.bydcollector.collector.BydCollectorApplication
import java.io.File
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], application = BydCollectorApplication::class)
class RuntimeUiRecoveryTest {
    @Suppress("DEPRECATION")
    @Test fun recoveryWithoutBroadcastRequiresTheMatchingUiForEachOwnerInstallation() {
        val app = RuntimeEnvironment.getApplication() as BydCollectorApplication
        val packages = shadowOf(app.packageManager)
        val owner = packages.getInternalMutablePackageInfo(app.packageName)
        owner.signatures = arrayOf(Signature("1234"))
        owner.firstInstallTime = 100
        owner.lastUpdateTime = 100
        fun recover() = RuntimeUiInstaller.recover(app).get(30, TimeUnit.SECONDS)

        recover() // A fresh install must not need a UI package or an ADB key.
        owner.lastUpdateTime = 200
        val missing = assertFailsWith<ExecutionException> { recover() }
        assertIs<ClientAdbUnavailable>(missing.cause)
        assertTrue(RuntimeUiInstaller.replacementPending(app))

        val apk = File(app.cacheDir, "installed.apk")
        app.assets.open("collector-ui.apk").use { input -> apk.outputStream().use { input.copyTo(it) } }
        packages.installPackage(PackageInfo().apply {
            packageName = RuntimeEndpoint.UI_PACKAGE
            signatures = owner.signatures
            applicationInfo = ApplicationInfo().also {
                it.packageName = packageName
                it.uid = app.applicationInfo.uid + 1
                it.sourceDir = apk.path
            }
            lastUpdateTime = 201
        })
        val recovered = RuntimeUiInstaller.recover(app)
        val replaced = RuntimeUiInstaller.recover(app, packageReplaced = true)
        RuntimeUiInstaller.ensureClient(app).finished.get(30, TimeUnit.SECONDS)
        recovered.get(30, TimeUnit.SECONDS)
        replaced.get(30, TimeUnit.SECONDS)
        assertFalse(RuntimeUiInstaller.replacementPending(app))
        owner.lastUpdateTime++ // Same versionCode, new installation.
        assertTrue(RuntimeUiInstaller.replacementPending(app))
        recover()
        assertFalse(RuntimeUiInstaller.replacementPending(app))

        val client = packages.getInternalMutablePackageInfo(RuntimeEndpoint.UI_PACKAGE)
        client.signatures = arrayOf(Signature("4567"))
        assertIs<IllegalStateException>(assertFailsWith<ExecutionException> { recover() }.cause)
        client.signatures = owner.signatures
        val path = client.applicationInfo!!.sourceDir
        client.applicationInfo!!.sourceDir = "$path.new"
        assertTrue(RuntimeUiInstaller.replacementPending(app))
        client.applicationInfo!!.sourceDir = path
        client.lastUpdateTime++
        apk.writeText("different UI")
        assertIs<ClientAdbUnavailable>(assertFailsWith<ExecutionException> { recover() }.cause)
        assertTrue(RuntimeUiInstaller.replacementPending(app))
    }
}
