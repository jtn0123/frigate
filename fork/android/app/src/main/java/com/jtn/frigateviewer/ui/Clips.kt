package com.jtn.frigateviewer.ui

import android.content.res.Resources
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.jtn.frigateviewer.AppPattern
import com.jtn.frigateviewer.R
import com.jtn.frigateviewer.data.ClipRange
import com.jtn.frigateviewer.data.ClipRequest
import com.jtn.frigateviewer.data.ExportInfo
import com.jtn.frigateviewer.data.Failure
import com.jtn.frigateviewer.data.FrigateApi
import com.jtn.frigateviewer.data.MediaFiles
import com.jtn.frigateviewer.data.Remote
import com.jtn.frigateviewer.data.ReviewItem
import com.jtn.frigateviewer.data.copyKey
import com.jtn.frigateviewer.data.remote
import com.jtn.frigateviewer.data.reviewSnapshot
import com.jtn.frigateviewer.data.saveClip
import java.time.Clock
import java.time.DateTimeException
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.format.ResolverStyle
import java.util.Locale
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.job
import kotlinx.coroutines.launch

/** How saving one item's clip is going. */
sealed interface ClipState {
    /** The server is cutting the clip. */
    data object Preparing : ClipState

    data object Downloading : ClipState

    data class Saved(val uri: String) : ClipState

    /** Saving stopped with [message]; [failure] says why, so one that ends the session can sign out. */
    data class Failed(val message: UiText, val failure: Failure? = null) : ClipState {
        constructor(failure: Failure) : this(failure.clipMessage, failure)
    }
}

internal val Failure.clipMessage: UiText
    get() = when {
        this !is Failure.Http -> text
        reason != null -> UiText.Plain(reason)
        code == 400 && path?.contains("/api/export/") == true -> uiText(R.string.clips_no_recordings)
        else -> uiText(R.string.failure_http, code)
    }

internal fun UiText.clipFailureText(resources: Resources): String {
    val reason = resolve(resources).trimEnd()
    val sentence = if (reason.endsWith(".") || reason.endsWith("!") || reason.endsWith("?")) reason else "$reason."
    return resources.getString(R.string.clip_save_failed, sentence)
}

/**
 * Where clips are saved. On a phone that is background work that goes on
 * after the app leaves ([com.jtn.frigateviewer.work.WorkClipJobs]); in
 * process otherwise ([ScopedClipJobs]).
 */
interface ClipJobs {
    /**
     * Saves [request]'s clip, unless the same item's is already underway, and
     * follows it: the flow ends with [ClipState.Saved] or [ClipState.Failed],
     * or with null if the work was cancelled. [onExport] is told the ID of the
     * server export it waits for, once there is one, perhaps more than once.
     */
    fun save(api: FrigateApi, request: ClipRequest, onExport: (String) -> Unit = {}): Flow<ClipState?>

    /** Stops every clip still saving, as when signing out. */
    fun cancelAll()
}

/** Saves clips in the collecting coroutine itself, so they stop with it; for tests and as a fallback. */
class ScopedClipJobs(private val media: MediaFiles) : ClipJobs {
    override fun save(api: FrigateApi, request: ClipRequest, onExport: (String) -> Unit): Flow<ClipState?> = flow {
        emit(if (request.existingExportId == null) ClipState.Preparing else ClipState.Downloading)
        val result = remote { api.saveClip(media, request, onStarted = { onExport(it) }, onDownloading = { emit(ClipState.Downloading) }) }
        emit(result.clipState)
    }

    override fun cancelAll() = Unit
}

/** What a finished save comes to. */
internal val Remote<String>.clipState: ClipState
    get() = when (this) {
        is Remote.Ready -> ClipState.Saved(value)
        is Remote.Failed -> ClipState.Failed(failure)
        Remote.Loading -> ClipState.Preparing
    }

/** Something for the share sheet. */
data class ShareRequest(val uri: String, val mime: String)

/**
 * Saving review items' clips to the phone and sharing their snapshots. Clips
 * are saved by [jobs], in the background on a phone, so one keeps saving after
 * its screen, or the app, is left; [scope] follows them for the screens.
 */
class Clips(
    private val scope: CoroutineScope,
    private val onSessionLost: (UiText?) -> Unit,
    private val media: MediaFiles?,
    private val jobs: ClipJobs? = media?.let(::ScopedClipJobs),
) {
    var states by mutableStateOf<Map<String, ClipState>>(emptyMap())
        private set

    /** A share waiting for the screen to open the share sheet; cleared with [shared]. */
    var share by mutableStateOf<ShareRequest?>(null)
        private set

    /** Items whose snapshot is being fetched to share; their Share button waits meanwhile. */
    var sharingSnapshots by mutableStateOf<Set<String>>(emptySet())
        private set

    /** A one-time message, such as a snapshot that could not be fetched; cleared with [noticeShown]. */
    var notice by mutableStateOf<UiText?>(null)
        private set

    /**
     * The server exports this session's clips are made from, by ID, so Saved
     * Clips lists each one, even one of older footage than its pages reach.
     */
    var startedExports by mutableStateOf<Set<String>>(emptySet())
        private set

    /** Saved Clips' pages, kept while a clip opened from them plays. */
    internal val savedList = SavedClipList(onSessionLost)

    private val downloads = mutableMapOf<String, Job>()

    val available: Boolean get() = media != null && jobs != null

    fun save(api: FrigateApi, item: ReviewItem, cameraLabel: String, range: ClipRange? = null): Job? {
        val default = item.endTime?.let { end -> ClipRange(item.startTime.toLong() - PADDING_SECONDS, end.toLong() + PADDING_SECONDS) }
        val selected = range ?: default ?: return null
        val name = if (selected == default) clipName(cameraLabel, item.startTime) else clipName(cameraLabel, selected)
        // Older default-range work keeps its name. Distinct cuts cannot attach to one another after a restart.
        val workKey = if (selected == default) item.id else "${item.id}/${selected.start}/${selected.end}"
        return save(api, item.id, ClipRequest(workKey, item.camera, selected.start, selected.end, name, cameraLabel = cameraLabel))
    }

    internal fun save(api: FrigateApi, stateKey: String, request: ClipRequest): Job? {
        val jobs = jobs.takeIf { media != null } ?: return null
        if (states[stateKey].busy || !ClipRange(request.start, request.end).valid) return null
        states = states + (stateKey to ClipState.Preparing)
        return scope.launch {
            jobs.save(api, request) { id -> if (id !in startedExports) startedExports = startedExports + id }.collect { state ->
                val failure = (state as? ClipState.Failed)?.failure
                if (failure?.endsSession == true) onSessionLost(failure.signInReason)
                states = if (state == null) states - stateKey else states + (stateKey to state)
            }
        }
    }

    fun shareClip(item: ReviewItem) = shareClip(item.id)

    internal fun shareClip(key: String) {
        (states[key] as? ClipState.Saved)?.let { share = ShareRequest(it.uri, "video/mp4") }
    }

    internal suspend fun refreshPhoneCopy(api: FrigateApi, info: ExportInfo, missingUri: String? = null) {
        val key = info.downloadKey
        if (missingUri != null) {
            if ((states[key] as? ClipState.Saved)?.uri == missingUri) states = states - key
            showNotice(uiText(R.string.clips_phone_copy_missing))
        }
        val files = media ?: return
        val previous = states[key]
        if (previous.busy) return
        val uri = files.savedExport(api.copyKey(info.id))
        if (states[key] == previous) {
            if (uri != null) {
                states = states + (key to ClipState.Saved(uri))
            } else if (previous is ClipState.Saved) {
                states = states - key
            }
        }
    }

    /** Streams an existing server export to Movies/Frigate, optionally handing the URI to the share sheet. */
    internal fun download(api: FrigateApi, info: ExportInfo, sharing: Boolean, cameraLabel: String = info.camera) {
        val jobs = jobs ?: return
        val key = info.downloadKey
        if (states[key].busy) return
        if (states[key] is ClipState.Saved) {
            if (sharing) shareClip(key)
            return
        }
        states = states + (key to ClipState.Downloading)
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                val request =
                    ClipRequest(key, info.camera, info.date?.toLong() ?: -1, 0, info.name, info.id, cameraLabel, sharing = sharing)
                jobs.save(api, request).collect { state ->
                    val failure = (state as? ClipState.Failed)?.failure
                    if (failure?.endsSession == true) onSessionLost(failure.signInReason)
                    ensureActive()
                    states = if (state == null) states - key else states + (key to state)
                    if (state is ClipState.Saved) {
                        if (sharing) shareClip(key) else showNotice(uiText(R.string.clip_saved))
                    }
                }
            } finally {
                downloads.remove(key, coroutineContext.job)
            }
        }
        downloads[key] = job
        job.start()
    }

    /** Shares [item]'s snapshot; null when it is already being fetched (a double tap) or there is nowhere to put it. */
    fun shareSnapshot(api: FrigateApi, item: ReviewItem, cameraLabel: String): Job? {
        val files = media
        if (files == null || item.id in sharingSnapshots) return null
        sharingSnapshots = sharingSnapshots + item.id
        return scope.launch {
            try {
                val result = loadRemote(onSessionLost) {
                    files.shareable("${clipName(cameraLabel, item.startTime)}.jpg", api.reviewSnapshot(item))
                }
                when (result) {
                    is Remote.Ready -> share = ShareRequest(result.value, "image/jpeg")
                    is Remote.Failed -> notice = uiText(R.string.clip_snapshot_failed, result.text)
                    Remote.Loading -> Unit
                }
            } finally {
                sharingSnapshots = sharingSnapshots - item.id
            }
        }
    }

    fun shared() {
        share = null
    }

    internal fun showNotice(message: UiText) {
        notice = message
    }

    fun noticeShown() {
        notice = null
    }

    /** Forgets everything, and stops any clip still saving, for a new session. */
    fun reset() {
        downloads.values.toList().forEach { it.cancel() }
        downloads.clear()
        jobs?.cancelAll()
        states = emptyMap()
        startedExports = emptySet()
        savedList.reset()
        sharingSnapshots = emptySet()
        share = null
        notice = null
    }
}

private val generatedName = AppPattern.GENERATED_NAME.regex

/** In a notification the date stays absolute and the recording time precedes even a long camera label. */
internal fun ExportInfo.displayTitle(
    cameraLabel: String,
    end: Double? = null,
    notificationClock24: Boolean? = null,
    clock: Clock = Clock.systemDefaultZone(),
): UiText {
    val match = generatedName.matchEntire(name)
    val server = ServerRange.parse(this)
    val start = date
    val generated = match != null || server != null
    if (name.isNotBlank() && (start == null || !generated)) return UiText.Plain(name)
    val label = cameraLabel.ifBlank { camera.ifBlank { id } }
    if (start == null) {
        return if (label == id) UiText.Plain(id) else uiText(R.string.clip_title_parts, label, id)
    }
    val finish = end ?: match?.endTimestamp() ?: server?.lengthSeconds?.let { start + it }
    val withSeconds = name.isBlank() || server != null
    return formatClipTitle(label, start, finish, withSeconds, notificationClock24, clock)
}

private fun formatClipTitle(
    label: String,
    start: Double,
    finish: Double?,
    withSeconds: Boolean,
    notificationClock24: Boolean?,
    clock: Clock,
): UiText {
    val patterns = timePatterns(notificationClock24 ?: use24HourClock)
    val at = Instant.ofEpochSecond(start.toLong()).atZone(clock.zone)
    val day = clipDay(at.toLocalDate(), patterns, relative = notificationClock24 == null, clock = clock)
    val dateTime = uiText(R.string.clip_title_date, day, at.format(if (withSeconds) patterns.clock else patterns.time))
    val whenAndLength = if (finish != null && finish > start) {
        uiText(R.string.clip_title_parts, dateTime, clipLength(kotlin.math.ceil(finish - start).toInt()))
    } else {
        dateTime
    }
    return if (notificationClock24 == null) {
        uiText(R.string.clip_title_parts, label, whenAndLength)
    } else {
        uiText(R.string.clip_title_parts, whenAndLength, label)
    }
}

private fun MatchResult.endTimestamp(): Double? = groups[2]?.value?.let { stamp ->
    try {
        LocalDateTime.parse(stamp, nameFormat).toEpochSecond(ZoneOffset.of(groupValues[3])).toDouble()
    } catch (_: DateTimeException) {
        null
    }
}

/**
 * Recognizes Frigate's unnamed export format (`"<camera> YYYY-MM-DD HH:MM:SS YYYY-MM-DD HH:MM:SS"`).
 * The recorder writes wall times in `ui.timezone` (or its process zone), while `Export.date` is the
 * true start instant. A null [lengthSeconds] means the name is recognized but a clock change makes
 * the duration ambiguous across zones sharing the start offset.
 */
private data class ServerRange(val lengthSeconds: Long?) {
    companion object {
        private val stamp = DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss", Locale.ROOT).withResolverStyle(ResolverStyle.STRICT)
        private const val STAMP_LENGTH = 19
        private const val MAX_ZONE_OFFSET_SECONDS = 64_800L
        private val zoneRules by lazy {
            ZoneId.getAvailableZoneIds().map { ZoneId.of(it).rules }.distinct()
        }

        fun parse(info: ExportInfo): ServerRange? {
            val start = info.date?.toLong()
            val stamps = info.camera.takeIf { it.isNotBlank() }
                ?.let { info.name.removePrefix("${it.replace('_', ' ')} ") }
                ?.takeIf { it != info.name && it.length == STAMP_LENGTH * 2 + 1 && it[STAMP_LENGTH] == ' ' }
            if (start == null || stamps == null) return null
            return try {
                val first = LocalDateTime.parse(stamps.take(STAMP_LENGTH), stamp)
                val last = LocalDateTime.parse(stamps.takeLast(STAMP_LENGTH), stamp)
                forInstants(Instant.ofEpochSecond(start), first, last)
            } catch (_: DateTimeException) {
                null
            }
        }

        private fun forInstants(startInstant: Instant, first: LocalDateTime, last: LocalDateTime): ServerRange? {
            // Even a matching camera and two valid dates can be a custom name from a different recording.
            val offsetSeconds = first.toEpochSecond(ZoneOffset.UTC) - startInstant.epochSecond
            if (offsetSeconds !in -MAX_ZONE_OFFSET_SECONDS..MAX_ZONE_OFFSET_SECONDS || offsetSeconds % 60 != 0L) return null
            val lengths = possibleLengths(startInstant, ZoneOffset.ofTotalSeconds(offsetSeconds.toInt()), last)
            return when (lengths.size) {
                0 -> null
                1 -> ServerRange(lengths.first())
                else -> ServerRange(null)
            }
        }

        private fun possibleLengths(startInstant: Instant, startOffset: ZoneOffset, last: LocalDateTime): Set<Long> {
            val lengths = LinkedHashSet<Long>(2)
            for (rules in zoneRules) {
                if (rules.getOffset(startInstant) != startOffset) continue
                for (endOffset in rules.getValidOffsets(last)) {
                    val seconds = Duration.between(startInstant, last.toInstant(endOffset)).seconds
                    if (seconds in 1L..Int.MAX_VALUE) lengths += seconds
                    if (lengths.size > 1) return lengths
                }
            }
            return lengths
        }
    }
}

internal fun clipDay(
    date: LocalDate,
    patterns: TimePatterns = timePatterns(),
    relative: Boolean = true,
    clock: Clock = Clock.systemDefaultZone(),
): UiText {
    val today = LocalDate.now(clock)
    return when {
        relative && date == today -> uiText(R.string.day_today)
        relative && date == today.minusDays(1) -> uiText(R.string.day_yesterday)
        else -> UiText.Plain(date.format(if (date.year == today.year) patterns.shortDay else patterns.shortDayYear))
    }
}

internal fun clipLength(seconds: Int): UiText {
    val minutes = seconds / 60
    val remainder = seconds % 60
    return when {
        minutes == 0 -> uiPlural(R.plurals.clip_seconds, seconds)
        remainder == 0 -> uiPlural(R.plurals.clip_minutes, minutes)
        else -> uiText(R.string.clip_length_parts, uiPlural(R.plurals.clip_minutes, minutes), uiPlural(R.plurals.clip_seconds, remainder))
    }
}

private val nameFormat = DateTimeFormatter.ofPattern("yyyy-MM-dd HH.mm.ss")

/** "Driveway 2026-10-30 21.40.12": sorts by time and is safe as a file name. */
internal fun clipName(cameraLabel: String, start: Double): String {
    val label = cameraLabel.replace(AppPattern.UNSAFE_CAMERA_LABEL.regex, "").trim().ifEmpty { "Camera" }
    return "$label ${fileTimestamp(start)}"
}

internal fun fileTimestamp(time: Double): String = Instant.ofEpochSecond(time.toLong()).atZone(ZoneId.systemDefault()).format(nameFormat)

/** The end and its UTC offset distinguish even two cuts ending in the repeated hour of a clock change. */
internal fun clipName(cameraLabel: String, range: ClipRange): String {
    val end = Instant.ofEpochSecond(range.end).atZone(ZoneId.systemDefault())
    return "${clipName(cameraLabel, range.start.toDouble())} - ${end.format(nameFormat)} ${end.offset.id.replace(":", "")}"
}

internal const val PADDING_SECONDS = 5L
internal val ClipState?.busy get() = this == ClipState.Preparing || this == ClipState.Downloading
