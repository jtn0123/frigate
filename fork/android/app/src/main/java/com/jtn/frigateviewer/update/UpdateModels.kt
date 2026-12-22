package com.jtn.frigateviewer.update

import android.content.Intent
import com.jtn.frigateviewer.R
import com.jtn.frigateviewer.ui.UiText
import com.jtn.frigateviewer.ui.uiText
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** Machine-readable manifest attached as `release.json` to an `android-v*` GitHub release. */
@Serializable
data class ReleaseManifest(
    val versionCode: Int,
    val versionName: String,
    val apk: String,
    val sha256: String,
    val minSdk: Int,
)

@Serializable
internal data class GitHubRelease(
    @SerialName("tag_name") val tagName: String = "",
    val name: String? = null,
    val body: String? = null,
    val draft: Boolean = false,
    val prerelease: Boolean = false,
    val assets: List<GitHubAsset> = emptyList(),
)

@Serializable
internal data class GitHubAsset(
    val name: String = "",
    @SerialName("browser_download_url") val browserDownloadUrl: String = "",
    val size: Long = 0L,
)

/** A validated, compatible update discovered from GitHub releases. */
@Serializable
data class AvailableUpdate(
    val tagName: String,
    val versionCode: Int,
    val versionName: String,
    val minSdk: Int,
    val apkName: String,
    val apkUrl: String,
    val apkSize: Long,
    val sha256: String,
    val releaseNotes: String,
)

/** Saved update state persisted in SettingsStore. */
data class UpdateRecord(
    val lastCheckMs: Long = 0L,
    val available: AvailableUpdate? = null,
    val retryIntervalMs: Long = AppUpdater.CHECK_INTERVAL_MS,
    val failure: UpdateFailure? = null,
)

enum class UpdateFailure {
    NETWORK,
    RATE_LIMITED,
    NOT_FOUND,
    INVALID_RESPONSE,
    ;

    fun toUiText(): UiText = when (this) {
        NETWORK -> uiText(R.string.update_error_network)
        RATE_LIMITED -> uiText(R.string.update_error_rate_limited)
        NOT_FOUND -> uiText(R.string.update_error_not_found)
        INVALID_RESPONSE -> uiText(R.string.update_error_invalid_response)
    }
}

sealed interface UpdateCheckResult {
    data class Available(val update: AvailableUpdate) : UpdateCheckResult

    data object UpToDate : UpdateCheckResult

    data class Failed(val reason: UpdateFailure) : UpdateCheckResult
}

/** Package identity and signing certificate SHA-256 digests inspected from an APK archive. */
data class ApkMetadata(
    val packageName: String,
    val versionCode: Long,
    val certDigests: Set<String>,
)

sealed interface ApkVerificationResult {
    data object Verified : ApkVerificationResult

    data class Rejected(val reason: RejectionReason) : ApkVerificationResult
}

enum class RejectionReason {
    SHA256_MISMATCH,
    UNREADABLE_ARCHIVE,
    PACKAGE_NAME_MISMATCH,
    VERSION_NOT_NEWER,
    CERTIFICATE_MISMATCH,
    ;

    fun toUiText(): UiText = when (this) {
        SHA256_MISMATCH -> uiText(R.string.update_error_sha256)
        UNREADABLE_ARCHIVE -> uiText(R.string.update_error_archive)
        PACKAGE_NAME_MISMATCH -> uiText(R.string.update_error_package)
        VERSION_NOT_NEWER -> uiText(R.string.update_error_version)
        CERTIFICATE_MISMATCH -> uiText(R.string.update_error_signature)
    }
}

sealed interface InstallStatusEvent {
    data class PendingUserAction(val sessionId: Int, val confirmIntent: Intent) : InstallStatusEvent

    data class Success(val sessionId: Int) : InstallStatusEvent

    data class Aborted(val sessionId: Int) : InstallStatusEvent

    data class Failed(val sessionId: Int, val message: UiText) : InstallStatusEvent
}

sealed interface UpdateInstallState {
    data object Idle : UpdateInstallState

    data object PermissionRequired : UpdateInstallState

    data class Downloading(val downloadedBytes: Long, val totalBytes: Long) : UpdateInstallState {
        val progress: Float?
            get() = if (totalBytes > 0L) (downloadedBytes.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f) else null
    }

    data object Verifying : UpdateInstallState

    data object Installing : UpdateInstallState

    data class PendingConfirmation(val sessionId: Int, val confirmIntent: Intent) : UpdateInstallState

    data object Installed : UpdateInstallState

    data class Error(val message: UiText) : UpdateInstallState
}
