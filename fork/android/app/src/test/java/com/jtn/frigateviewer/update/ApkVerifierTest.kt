package com.jtn.frigateviewer.update

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.Signature
import android.content.pm.SigningInfo
import androidx.test.core.app.ApplicationProvider
import java.io.File
import okhttp3.tls.HeldCertificate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowSigningInfo

@RunWith(RobolectricTestRunner::class)
class ApkVerifierTest {
    @get:Rule val temp = TemporaryFolder()

    private class FakeInspector(
        var archive: ApkMetadata?,
        var installed: ApkMetadata?,
    ) : ApkInspector {
        override fun inspectArchive(apkFile: File): ApkMetadata? = archive

        override fun inspectInstalled(): ApkMetadata? = installed
    }

    private fun writeApk(bytes: ByteArray = "fake-apk-payload".toByteArray()): Pair<File, String> {
        val file = File(temp.root, "update.apk").apply { writeBytes(bytes) }
        return file to sha256Hex(bytes)
    }

    @Test
    fun acceptsMatchingShaPackageNewerVersionAndSigningCerts() {
        val (file, sha) = writeApk()
        val cert = "1".repeat(64)
        val verifier = ApkVerifier(
            FakeInspector(
                archive = ApkMetadata("com.jtn.frigateviewer", 14L, setOf(cert)),
                installed = ApkMetadata("com.jtn.frigateviewer", 13L, setOf(cert)),
            ),
        )

        val result = verifier.verify(file, sha.uppercase(), "com.jtn.frigateviewer", 13L)

        assertEquals(ApkVerificationResult.Verified, result)
        assertTrue("Verified APK must remain for installation", file.exists())
    }

    @Test
    fun rejectsSha256MismatchAndDeletesFile() {
        val (file, _) = writeApk()
        val cert = "1".repeat(64)
        val verifier = ApkVerifier(
            FakeInspector(
                archive = ApkMetadata("com.jtn.frigateviewer", 14L, setOf(cert)),
                installed = ApkMetadata("com.jtn.frigateviewer", 13L, setOf(cert)),
            ),
        )

        val result = verifier.verify(file, "f".repeat(64), "com.jtn.frigateviewer", 13L)

        assertEquals(ApkVerificationResult.Rejected(RejectionReason.SHA256_MISMATCH), result)
        assertFalse("Rejected APK must be deleted", file.exists())
    }

    @Test
    fun rejectsUnreadableArchiveAndDeletesFile() {
        val (file, sha) = writeApk()
        val cert = "1".repeat(64)
        val verifier = ApkVerifier(
            FakeInspector(
                archive = null,
                installed = ApkMetadata("com.jtn.frigateviewer", 13L, setOf(cert)),
            ),
        )

        val result = verifier.verify(file, sha, "com.jtn.frigateviewer", 13L)

        assertEquals(ApkVerificationResult.Rejected(RejectionReason.UNREADABLE_ARCHIVE), result)
        assertFalse("Unreadable APK must be deleted", file.exists())
    }

    @Test
    fun rejectsPackageNameMismatchAndDeletesFile() {
        val (file, sha) = writeApk()
        val cert = "1".repeat(64)
        val verifier = ApkVerifier(
            FakeInspector(
                archive = ApkMetadata("com.evil.other", 14L, setOf(cert)),
                installed = ApkMetadata("com.jtn.frigateviewer", 13L, setOf(cert)),
            ),
        )

        val result = verifier.verify(file, sha, "com.jtn.frigateviewer", 13L)

        assertEquals(ApkVerificationResult.Rejected(RejectionReason.PACKAGE_NAME_MISMATCH), result)
        assertFalse("Wrong-package APK must be deleted", file.exists())
    }

    @Test
    fun rejectsSameOrOlderVersionCodeAndDeletesFile() {
        val cert = "1".repeat(64)
        for (badVersion in listOf(13L, 12L)) {
            val (file, sha) = writeApk("apk-$badVersion".toByteArray())
            val verifier = ApkVerifier(
                FakeInspector(
                    archive = ApkMetadata("com.jtn.frigateviewer", badVersion, setOf(cert)),
                    installed = ApkMetadata("com.jtn.frigateviewer", 13L, setOf(cert)),
                ),
            )

            val result = verifier.verify(file, sha, "com.jtn.frigateviewer", 13L)

            assertEquals(ApkVerificationResult.Rejected(RejectionReason.VERSION_NOT_NEWER), result)
            assertFalse("Non-newer APK ($badVersion) must be deleted", file.exists())
        }
    }

    @Test
    fun rejectsCertificateMismatchOrMissingCertsAndDeletesFile() {
        val certA = "1".repeat(64)
        val certB = "2".repeat(64)
        val cases = listOf(
            setOf(certB) to setOf(certA),
            setOf(certA, certB) to setOf(certA),
            emptySet<String>() to setOf(certA),
            setOf(certA) to emptySet<String>(),
        )
        for ((archiveCerts, installedCerts) in cases) {
            val (file, sha) = writeApk()
            val verifier = ApkVerifier(
                FakeInspector(
                    archive = ApkMetadata("com.jtn.frigateviewer", 14L, archiveCerts),
                    installed = ApkMetadata("com.jtn.frigateviewer", 13L, installedCerts),
                ),
            )

            val result = verifier.verify(file, sha, "com.jtn.frigateviewer", 13L)

            assertEquals(ApkVerificationResult.Rejected(RejectionReason.CERTIFICATE_MISMATCH), result)
            assertFalse("Wrong-cert APK must be deleted", file.exists())
        }
    }

    @Test
    fun androidApkInspectorReadsInstalledAndHandlesInvalidArchiveOnTiramisuPlus() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val pm = shadowOf(context.packageManager)
        val cert = HeldCertificate.Builder().commonName("Frigate Viewer").build().certificate
        val sigBytes = cert.encoded
        val sig = Signature(sigBytes)
        val signingInfo = SigningInfo().also { info ->
            Shadow.extract<ShadowSigningInfo>(info).setSignatures(arrayOf(sig))
        }
        pm.getInternalMutablePackageInfo(context.packageName).apply {
            longVersionCode = 13L
            this.signingInfo = signingInfo
        }
        val corruptApk = File(temp.root, "corrupt.apk").apply { writeBytes(byteArrayOf(1, 2, 3)) }

        val inspector = AndroidApkInspector(context)
        val installed = inspector.inspectInstalled()
        assertNotNull("Expected installed package metadata", installed)
        assertEquals(setOf(sha256Hex(sigBytes)), installed?.certDigests)
        assertNull("Corrupt APK must not parse", inspector.inspectArchive(corruptApk))

        val certTwo = HeldCertificate.Builder().commonName("Second Signer").build().certificate
        val multiInfo = SigningInfo().also { info ->
            Shadow.extract<ShadowSigningInfo>(info).setSignatures(arrayOf(sig, Signature(certTwo.encoded)))
        }
        assertEquals(
            setOf(sha256Hex(sigBytes), sha256Hex(certTwo.encoded)),
            AndroidApkInspector.extractCertDigests(multiInfo),
        )
        // Fallback to signingCertificateHistory when apkContentsSigners is empty/null.
        val historyOnlyInfo = SigningInfo().also { info ->
            val shadow = Shadow.extract<ShadowSigningInfo>(info)
            shadow.setSignatures(emptyArray())
            shadow.setPastSigningCertificates(arrayOf(sig, Signature(certTwo.encoded)))
        }
        assertEquals(
            setOf(sha256Hex(sigBytes), sha256Hex(certTwo.encoded)),
            AndroidApkInspector.extractCertDigests(historyOnlyInfo),
        )
        assertNull(AndroidApkInspector.extractCertDigests(null))
    }

    @Test
    @Config(sdk = [31])
    fun androidApkInspectorReadsArchiveAndInstalledSigningInfoOnPreTiramisu() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val pm = shadowOf(context.packageManager)
        val cert = HeldCertificate.Builder().commonName("Frigate Viewer").build().certificate
        val sigBytes = cert.encoded
        val sig = Signature(sigBytes)
        val signingInfo = SigningInfo().also { info ->
            Shadow.extract<ShadowSigningInfo>(info).setSignatures(arrayOf(sig))
        }
        pm.getInternalMutablePackageInfo(context.packageName).apply {
            longVersionCode = 13L
            this.signingInfo = signingInfo
        }
        val apkFile = File(temp.root, "sample.apk").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        val archiveInfo = PackageInfo().apply {
            packageName = context.packageName
            longVersionCode = 14L
            applicationInfo = ApplicationInfo().apply { packageName = context.packageName }
            this.signingInfo = signingInfo
        }
        pm.setPackageArchiveInfo(apkFile.absolutePath, archiveInfo)

        val inspector = AndroidApkInspector(context)
        val installed = inspector.inspectInstalled()
        val archive = inspector.inspectArchive(apkFile)

        assertNotNull("Expected installed package metadata", installed)
        assertNotNull("Expected archive package metadata", archive)
        assertEquals(context.packageName, archive?.packageName)
        assertEquals(14L, archive?.versionCode)
        assertEquals(installed?.certDigests, archive?.certDigests)
        assertEquals(setOf(sha256Hex(sigBytes)), archive?.certDigests)
    }
}
