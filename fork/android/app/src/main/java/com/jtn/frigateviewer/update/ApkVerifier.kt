package com.jtn.frigateviewer.update

import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.pm.SigningInfo
import android.os.Build
import java.io.File
import java.io.IOException
import java.security.MessageDigest

/** Reads package identity and signing certificates from an APK file and the installed app. */
interface ApkInspector {
    fun inspectArchive(apkFile: File): ApkMetadata?

    fun inspectInstalled(): ApkMetadata?
}

/** Real [ApkInspector] backed by Android's [PackageManager] and `GET_SIGNING_CERTIFICATES`. */
class AndroidApkInspector(private val context: Context) : ApkInspector {
    override fun inspectArchive(apkFile: File): ApkMetadata? {
        val pm = context.packageManager
        val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.getPackageArchiveInfo(
                apkFile.absolutePath,
                PackageManager.PackageInfoFlags.of(PackageManager.GET_SIGNING_CERTIFICATES.toLong()),
            )
        } else {
            LegacyPackageArchiveInfo.getPackageArchiveInfo(
                pm,
                apkFile.absolutePath,
                PackageManager.GET_SIGNING_CERTIFICATES,
            )
        }
        return info?.toMetadata()
    }

    override fun inspectInstalled(): ApkMetadata? {
        val pm = context.packageManager
        val info = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getPackageInfo(
                    context.packageName,
                    PackageManager.PackageInfoFlags.of(PackageManager.GET_SIGNING_CERTIFICATES.toLong()),
                )
            } else {
                LegacyPackageArchiveInfo.getPackageInfo(
                    pm,
                    context.packageName,
                    PackageManager.GET_SIGNING_CERTIFICATES,
                )
            }
        } catch (_: PackageManager.NameNotFoundException) {
            null
        }
        return info?.toMetadata()
    }

    internal companion object {
        fun PackageInfo.toMetadata(): ApkMetadata? {
            val certs = extractCertDigests(signingInfo) ?: return null
            return ApkMetadata(
                packageName = packageName,
                versionCode = longVersionCode,
                certDigests = certs,
            )
        }

        fun extractCertDigests(signingInfo: SigningInfo?): Set<String>? {
            if (signingInfo == null) return null
            val signers = if (signingInfo.hasMultipleSigners()) {
                signingInfo.apkContentsSigners
            } else {
                signingInfo.apkContentsSigners?.takeIf { it.isNotEmpty() } ?: signingInfo.signingCertificateHistory
            }
            if (signers.isNullOrEmpty()) return null
            return signers.mapTo(linkedSetOf()) { sha256Hex(it.toByteArray()) }
        }
    }
}

/**
 * Verifies a downloaded APK before installation:
 * 1. SHA-256 of the file on disk equals `release.json`'s `sha256`.
 * 2. Package name equals the installed app's package name.
 * 3. Archive versionCode is strictly greater than the installed app's versionCode.
 * 4. Archive signing certificate set equals the installed app's signingInfo certificate set.
 *
 * Deletes the file on any failure so unverified APKs never remain on disk.
 */
class ApkVerifier(private val inspector: ApkInspector) {
    fun verify(
        apkFile: File,
        expectedSha256: String,
        expectedPackageName: String,
        currentVersionCode: Long,
    ): ApkVerificationResult {
        val failure = findFailure(apkFile, expectedSha256, expectedPackageName, currentVersionCode)
        return if (failure == null) {
            ApkVerificationResult.Verified
        } else {
            apkFile.delete()
            ApkVerificationResult.Rejected(failure)
        }
    }

    private fun findFailure(
        apkFile: File,
        expectedSha256: String,
        expectedPackageName: String,
        currentVersionCode: Long,
    ): RejectionReason? {
        val actualDigest = computeFileSha256(apkFile)
        val shaMatches = actualDigest != null && MessageDigest.isEqual(
            expectedSha256.lowercase().toByteArray(Charsets.UTF_8),
            actualDigest.lowercase().toByteArray(Charsets.UTF_8),
        )
        return when {
            !shaMatches -> RejectionReason.SHA256_MISMATCH
            else -> inspectAndVerify(apkFile, expectedPackageName, currentVersionCode)
        }
    }

    private fun inspectAndVerify(
        apkFile: File,
        expectedPackageName: String,
        currentVersionCode: Long,
    ): RejectionReason? {
        val archive = inspector.inspectArchive(apkFile)
        val installed = if (archive != null) inspector.inspectInstalled() else null
        return when {
            archive == null -> RejectionReason.UNREADABLE_ARCHIVE
            installed == null -> RejectionReason.CERTIFICATE_MISMATCH
            else -> verifyMetadata(archive, installed, expectedPackageName, currentVersionCode)
        }
    }

    private fun verifyMetadata(
        archive: ApkMetadata,
        installed: ApkMetadata,
        expectedPackageName: String,
        currentVersionCode: Long,
    ): RejectionReason? = when {
        archive.packageName != expectedPackageName -> RejectionReason.PACKAGE_NAME_MISMATCH
        archive.versionCode <= currentVersionCode -> RejectionReason.VERSION_NOT_NEWER
        archive.certDigests.isEmpty() || installed.certDigests.isEmpty() -> RejectionReason.CERTIFICATE_MISMATCH
        archive.certDigests != installed.certDigests -> RejectionReason.CERTIFICATE_MISMATCH
        else -> null
    }
}

internal fun computeFileSha256(file: File): String? = try {
    val digest = MessageDigest.getInstance("SHA-256")
    val buffer = ByteArray(HASH_BUFFER_BYTES)
    file.inputStream().use { input ->
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            digest.update(buffer, 0, read)
        }
    }
    digest.digest().joinToString("") { "%02x".format(it) }
} catch (_: IOException) {
    null
}

internal fun sha256Hex(bytes: ByteArray): String =
    MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

private const val HASH_BUFFER_BYTES = 8 * 1024
