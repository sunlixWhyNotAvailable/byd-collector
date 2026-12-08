package com.bydcollector.collector.update

import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import com.bydcollector.collector.BuildConfig
import java.io.File
import java.io.FileInputStream
import java.security.MessageDigest
import java.util.Locale

class UpdateApkVerifier(private val context: Context) {
    fun validate(file: File): UpdateApkValidation {
        if (!file.isFile) return UpdateApkValidation.fail("downloaded APK is missing")
        val sha256 = sha256(file)
        val archive = archiveInfo(file) ?: return UpdateApkValidation.fail("downloaded file is not an APK")
        if (archive.packageName != context.packageName) {
            return UpdateApkValidation.fail("APK package mismatch: ${archive.packageName}")
        }
        val archiveVersion = archive.longVersion()
        if (archiveVersion <= BuildConfig.VERSION_CODE) {
            return UpdateApkValidation.fail("APK version is not newer: $archiveVersion")
        }
        val installed = installedInfo() ?: return UpdateApkValidation.fail("installed package info unavailable")
        val archiveDigests = certificateDigests(archive)
        val installedDigests = certificateDigests(installed)
        signerFailure(Build.VERSION.SDK_INT, archiveDigests, installedDigests)?.let { return UpdateApkValidation.fail(it) }
        return UpdateApkValidation.ok(sha256, identity(archive, archiveDigests))
    }

    internal fun installedIdentity(): UpdateApkIdentity? = installedInfo()?.let { info ->
        identity(info, certificateDigests(info))
    }

    internal fun archiveIdentity(file: File): UpdateApkIdentity? =
        if (file.isFile) archiveInfo(file)?.let { info -> identity(info, certificateDigests(info)) } else null

    internal fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        FileInputStream(file).use { input ->
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            while (true) {
                val read = input.read(buffer)
                if (read <= 0) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") { byte -> String.format(Locale.US, "%02x", byte.toInt() and 0xff) }
    }

    internal companion object {
        private const val TAG = "UpdateApkVerifier"

        /**
         * Android 9-10 getPackageArchiveInfo() collects archive certificates only for
         * GET_SIGNATURES; GET_SIGNING_CERTIFICATES alone leaves signingInfo null there.
         */
        @Suppress("DEPRECATION")
        fun archiveSignatureFlags(sdk: Int): Int = if (sdk >= Build.VERSION_CODES.P) {
            PackageManager.GET_SIGNING_CERTIFICATES or PackageManager.GET_SIGNATURES
        } else {
            PackageManager.GET_SIGNATURES
        }

        /** Null when signers match; an unreadable archive signer is not reported as a mismatch. */
        fun signerFailure(sdk: Int, archive: Set<String>, installed: Set<String>): String? = when {
            archive.isEmpty() -> "APK signer unavailable: sdk=$sdk archive_signers=0 installed=${installed.sorted()}"
            archive != installed -> "APK signing certificate mismatch: archive=${archive.sorted()} installed=${installed.sorted()}"
            else -> null
        }
    }

    private fun archiveInfo(file: File): PackageInfo? =
        context.packageManager.getPackageArchiveInfo(file.absolutePath, archiveSignatureFlags(Build.VERSION.SDK_INT))

    @Suppress("DEPRECATION")
    private fun installedInfo(): PackageInfo? {
        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            PackageManager.GET_SIGNING_CERTIFICATES
        } else {
            PackageManager.GET_SIGNATURES
        }
        return runCatching {
            context.packageManager.getPackageInfo(context.packageName, flags)
        }.onFailure { error ->
            Log.w(TAG, "installed package info unavailable", error)
        }.getOrNull()
    }

    @Suppress("DEPRECATION")
    private fun PackageInfo.longVersion(): Long {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) longVersionCode else versionCode.toLong()
    }

    @Suppress("DEPRECATION")
    private fun certificateDigests(info: PackageInfo): Set<String> {
        val signatures = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            info.signingInfo?.apkContentsSigners?.toList().orEmpty()
        } else {
            info.signatures?.toList().orEmpty()
        }
        return signatures.map { signature ->
            MessageDigest.getInstance("SHA-256")
                .digest(signature.toByteArray())
                .joinToString("") { byte -> String.format(Locale.US, "%02x", byte.toInt() and 0xff) }
        }.toSet()
    }

    private fun identity(info: PackageInfo, signerDigests: Set<String>) =
        UpdateApkIdentity(info.packageName, info.longVersion(), signerDigests)

}

data class UpdateApkIdentity(
    val packageName: String,
    val versionCode: Long,
    val signerDigests: Set<String>
)

data class UpdateApkValidation(
    val ok: Boolean,
    val message: String,
    val sha256: String? = null,
    val identity: UpdateApkIdentity? = null
) {
    companion object {
        fun ok(sha256: String, identity: UpdateApkIdentity): UpdateApkValidation =
            UpdateApkValidation(true, "APK verified", sha256, identity)
        fun fail(message: String): UpdateApkValidation = UpdateApkValidation(false, message)
    }
}
