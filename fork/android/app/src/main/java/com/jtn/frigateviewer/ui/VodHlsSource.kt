package com.jtn.frigateviewer.ui

import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.DataReader
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.Timeline
import androidx.media3.common.util.ExperimentalApi
import androidx.media3.common.util.ParsableByteArray
import androidx.media3.common.util.TimestampAdjuster
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.util.UriUtil
import androidx.media3.datasource.DataSource
import androidx.media3.exoplayer.analytics.PlayerId
import androidx.media3.exoplayer.hls.DefaultHlsExtractorFactory
import androidx.media3.exoplayer.hls.HlsExtractorFactory
import androidx.media3.exoplayer.hls.HlsManifest
import androidx.media3.exoplayer.hls.HlsMediaChunkExtractor
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.exoplayer.hls.playlist.HlsMediaPlaylist
import androidx.media3.exoplayer.source.ClippingMediaSource
import androidx.media3.exoplayer.source.ForwardingTimeline
import androidx.media3.exoplayer.source.LoadEventInfo
import androidx.media3.exoplayer.source.MediaLoadData
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.MediaSourceEventListener
import androidx.media3.exoplayer.source.WrappingMediaSource
import androidx.media3.extractor.ExtractorInput
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.TrackOutput
import java.io.IOException
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.math.abs

/**
 * Effective clip start and media timestamp shift discovered while extracting an HLS VOD source.
 *
 * When Frigate / nginx-vod drops a leading clip or splits an 8.93 s clip across HLS segment
 * boundaries, the first fMP4 segment loaded can start several seconds past its playlist
 * `#EXTINF` start time. Media3's [TimestampAdjuster] shifts every subsequent sample earlier by
 * that gap, so real media runs out before the declared playlist duration and freezes at the
 * boundary. [mediaShiftMs] restores the true playlist position for wall-clock mapping, and
 * [effectiveClipStartMs] reduces lead-in clipping so real unseen footage is not clipped away.
 */
internal data class HlsTimelineAdjustment(
    val effectiveClipStartMs: Long,
    val mediaShiftMs: Long,
)

internal data class ChunkSampleWindow(
    val initializedAdjuster: Boolean,
    val timestampOffsetUs: Long,
    val minSampleUs: Long,
    val maxSampleUs: Long,
    val estimatedEndUs: Long,
)

/** Builds an HLS VOD [MediaSource] that aligns its timeline duration and lead-in clip to actual media. */
@OptIn(UnstableApi::class, ExperimentalApi::class)
internal fun createVodHlsSource(
    dataSourceFactory: DataSource.Factory,
    url: String,
    clipStartMs: Long = 0L,
    onAdjustment: ((HlsTimelineAdjustment) -> Unit)? = null,
): MediaSource {
    val requestedClipMs = clipStartMs.coerceAtLeast(0L)
    val item = buildVodMediaItem(url, requestedClipMs, requestedClipMs)
    val tracker = ChunkTimestampTracker()
    val hlsSource = HlsMediaSource.Factory(dataSourceFactory)
        .setExtractorFactory(tracker.extractorFactory)
        .createMediaSource(item)
    var clippingSource: ClippingMediaSource? = null
    val vodSource = VodHlsSource(
        hlsSource = hlsSource,
        tracker = tracker,
        requestedClipStartMs = requestedClipMs,
        onClipStartChanged = { newClipStartMs ->
            clippingSource?.updateMediaItem(buildVodMediaItem(url, requestedClipMs, newClipStartMs))
        },
        onAdjustment = onAdjustment,
    )
    if (requestedClipMs <= 0L) return vodSource
    return ClippingMediaSource.Builder(vodSource)
        .setClippingConfiguration(item.clippingConfiguration)
        .setEnableClippingInMediaPeriod(true)
        .build()
        .also { clippingSource = it }
}

private fun buildVodMediaItem(url: String, requestedClipStartMs: Long, effectiveClipStartMs: Long): MediaItem {
    val builder = MediaItem.Builder().setUri(url).setTag(requestedClipStartMs)
    if (effectiveClipStartMs > 0L) {
        builder.setClippingConfiguration(
            MediaItem.ClippingConfiguration.Builder().setStartPositionMs(effectiveClipStartMs).build(),
        )
    }
    return builder.build()
}

/**
 * Pure detector for a missing-head HLS segment where [TimestampAdjuster] shifted samples earlier.
 *
 * Distinguishes a dropped segment head (where `declaredDuration - actualDuration` matches
 * `-timestampOffsetUs`, as with nginx-vod's rounded `clipFrom` or 8.93 s segment split) from a
 * stream with a uniform non-zero base PTS (where the chunk still spans its full declared duration).
 */
internal fun detectMissingHeadShiftUs(
    chunk: ChunkSampleWindow,
    declaredStartUs: Long,
    declaredEndUs: Long,
): Long? {
    val missingBounds = declaredStartUs == C.TIME_UNSET || declaredEndUs <= declaredStartUs
    val invalidChunk = chunk.timestampOffsetUs == C.TIME_UNSET || chunk.minSampleUs == C.TIME_UNSET ||
        chunk.estimatedEndUs <= chunk.minSampleUs
    if (missingBounds || invalidChunk) return null
    val negativeShiftUs = -chunk.timestampOffsetUs
    val declaredDurationUs = declaredEndUs - declaredStartUs
    val actualDurationUs = chunk.estimatedEndUs - chunk.minSampleUs
    val shortfallUs = declaredDurationUs - actualDurationUs
    return if (negativeShiftUs >= MIN_SHIFT_US && abs(shortfallUs - negativeShiftUs) <= SHIFT_MATCH_TOLERANCE_US) {
        negativeShiftUs
    } else {
        0L
    }
}

@OptIn(UnstableApi::class)
internal fun isLastPlaylistSegment(
    loadUri: Uri,
    dataSpecUri: Uri,
    declaredEndUs: Long,
    playlist: HlsMediaPlaylist,
): Boolean {
    val lastSegment = playlist.segments.lastOrNull() ?: return false
    val lastUri = UriUtil.resolveToUri(playlist.baseUri, lastSegment.url)
    return loadUri == lastUri ||
        dataSpecUri == lastUri ||
        (declaredEndUs != C.TIME_UNSET && abs(declaredEndUs - playlist.durationUs) <= LAST_SEGMENT_END_TOLERANCE_US)
}

@OptIn(UnstableApi::class)
internal class ChunkTimestampTracker(
    private val delegateFactory: HlsExtractorFactory = DefaultHlsExtractorFactory(),
) {
    private val completedChunks = ConcurrentLinkedQueue<ChunkSampleWindow>()

    val extractorFactory: HlsExtractorFactory = object : HlsExtractorFactory {
        override fun createExtractor(
            uri: Uri,
            format: Format,
            muxedCaptionFormats: MutableList<Format>?,
            timestampAdjuster: TimestampAdjuster,
            responseHeaders: MutableMap<String, MutableList<String>>,
            sniffingExtractorInput: ExtractorInput,
            playerId: PlayerId,
        ): HlsMediaChunkExtractor {
            val delegate = delegateFactory.createExtractor(
                uri,
                format,
                muxedCaptionFormats,
                timestampAdjuster,
                responseHeaders,
                sniffingExtractorInput,
                playerId,
            )
            return TrackingChunkExtractor(delegate, timestampAdjuster, ::publishCompleted)
        }
    }

    fun takeLastCompleted(): ChunkSampleWindow? = completedChunks.poll()

    private fun publishCompleted(window: ChunkSampleWindow) {
        completedChunks.add(window)
    }
}

@OptIn(UnstableApi::class)
private class TrackingChunkExtractor(
    private val delegate: HlsMediaChunkExtractor,
    private val timestampAdjuster: TimestampAdjuster,
    private val onCompleted: (ChunkSampleWindow) -> Unit,
) : HlsMediaChunkExtractor {
    private val videoStats = TrackSampleStats()
    private val audioStats = TrackSampleStats()
    private var chunkActive = false
    private var initializedDuringChunk = false

    override fun init(extractorOutput: ExtractorOutput) {
        delegate.init(TrackingExtractorOutput(extractorOutput, videoStats, audioStats))
    }

    override fun read(extractorInput: ExtractorInput): Boolean {
        if (!chunkActive) {
            videoStats.reset()
            audioStats.reset()
            initializedDuringChunk = !timestampAdjuster.isInitialized()
            chunkActive = true
        }
        val more = try {
            delegate.read(extractorInput)
        } catch (error: IOException) {
            chunkActive = false
            throw error
        }
        if (!more) {
            finishChunk()
        }
        return more
    }

    override fun isPackedAudioExtractor(): Boolean = delegate.isPackedAudioExtractor()

    override fun isReusable(): Boolean = delegate.isReusable()

    override fun recreate(): HlsMediaChunkExtractor =
        TrackingChunkExtractor(delegate.recreate(), timestampAdjuster, onCompleted)

    override fun onTruncatedSegmentParsed() {
        delegate.onTruncatedSegmentParsed()
        if (chunkActive) finishChunk()
    }

    private fun finishChunk() {
        chunkActive = false
        val primary = if (videoStats.count > 0) videoStats else audioStats
        val estimatedEndUs = primary.estimatedEndUs()
        if (primary.count > 0 && estimatedEndUs != C.TIME_UNSET) {
            val offsetUs = if (timestampAdjuster.isInitialized()) timestampAdjuster.timestampOffsetUs else C.TIME_UNSET
            onCompleted(
                ChunkSampleWindow(
                    initializedAdjuster = initializedDuringChunk && timestampAdjuster.isInitialized(),
                    timestampOffsetUs = offsetUs,
                    minSampleUs = primary.minUs,
                    maxSampleUs = primary.maxUs,
                    estimatedEndUs = estimatedEndUs,
                ),
            )
        }
    }
}

@OptIn(UnstableApi::class)
private class TrackingExtractorOutput(
    private val delegate: ExtractorOutput,
    private val videoStats: TrackSampleStats,
    private val audioStats: TrackSampleStats,
) : ExtractorOutput {
    override fun track(id: Int, type: Int): TrackOutput {
        val target = delegate.track(id, type)
        return when (type) {
            C.TRACK_TYPE_VIDEO -> TrackingTrackOutput(target, videoStats)
            C.TRACK_TYPE_AUDIO -> TrackingTrackOutput(target, audioStats)
            else -> target
        }
    }

    override fun endTracks() = delegate.endTracks()

    override fun seekMap(seekMap: SeekMap) = delegate.seekMap(seekMap)
}

@OptIn(UnstableApi::class)
private class TrackingTrackOutput(
    private val delegate: TrackOutput,
    private val stats: TrackSampleStats,
) : TrackOutput {
    override fun format(format: Format) = delegate.format(format)

    override fun sampleData(input: DataReader, length: Int, allowEndOfInput: Boolean, sampleDataPart: Int): Int =
        delegate.sampleData(input, length, allowEndOfInput, sampleDataPart)

    override fun sampleData(data: ParsableByteArray, length: Int, sampleDataPart: Int) =
        delegate.sampleData(data, length, sampleDataPart)

    override fun sampleMetadata(timeUs: Long, flags: Int, size: Int, offset: Int, cryptoData: TrackOutput.CryptoData?) {
        stats.record(timeUs)
        delegate.sampleMetadata(timeUs, flags, size, offset, cryptoData)
    }
}

internal class TrackSampleStats {
    var minUs: Long = C.TIME_UNSET
        private set
    var maxUs: Long = C.TIME_UNSET
        private set
    var count: Int = 0
        private set

    fun reset() {
        minUs = C.TIME_UNSET
        maxUs = C.TIME_UNSET
        count = 0
    }

    fun record(timeUs: Long) {
        if (timeUs == C.TIME_UNSET) return
        if (minUs == C.TIME_UNSET || timeUs < minUs) minUs = timeUs
        if (maxUs == C.TIME_UNSET || timeUs > maxUs) maxUs = timeUs
        count++
    }

    fun estimatedEndUs(): Long {
        if (count <= 0 || maxUs == C.TIME_UNSET) return C.TIME_UNSET
        val tailUs = if (count > 1 && maxUs > minUs) {
            ((maxUs - minUs) / (count - 1)).coerceIn(0L, MAX_FRAME_TAIL_US)
        } else {
            DEFAULT_FRAME_TAIL_US
        }
        return maxUs + tailUs
    }
}

@OptIn(UnstableApi::class)
internal class VodHlsSource(
    hlsSource: MediaSource,
    private val tracker: ChunkTimestampTracker,
    private val requestedClipStartMs: Long = 0L,
    private val onClipStartChanged: ((Long) -> Unit)? = null,
    private val onAdjustment: ((HlsTimelineAdjustment) -> Unit)? = null,
) : WrappingMediaSource(hlsSource) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private var childTimeline: Timeline? = null
    private var mediaPlaylist: HlsMediaPlaylist? = null
    private var currentMediaItem: MediaItem? = null
    private var effectiveDurationUs: Long = C.TIME_UNSET
    private var effectiveClipStartMs: Long = requestedClipStartMs.coerceAtLeast(0L)
    private var lastReportedAdjustment: HlsTimelineAdjustment? = null
    private var loadListener: MediaSourceEventListener? = null

    override fun updateMediaItem(mediaItem: MediaItem) {
        currentMediaItem = mediaItem
        super.updateMediaItem(mediaItem)
        childTimeline?.let { refreshSourceInfo(applyTimelineAdjustments(it)) }
    }

    override fun prepareSourceInternal() {
        val handler = Handler(Looper.myLooper() ?: Looper.getMainLooper())
        val listener = object : MediaSourceEventListener {
            override fun onLoadCompleted(
                windowIndex: Int,
                mediaPeriodId: MediaSource.MediaPeriodId?,
                loadEventInfo: LoadEventInfo,
                mediaLoadData: MediaLoadData,
            ) {
                handleLoadCompleted(loadEventInfo, mediaLoadData)
            }

            override fun onLoadCanceled(
                windowIndex: Int,
                mediaPeriodId: MediaSource.MediaPeriodId?,
                loadEventInfo: LoadEventInfo,
                mediaLoadData: MediaLoadData,
            ) {
                if (mediaLoadData.dataType == C.DATA_TYPE_MEDIA) tracker.takeLastCompleted()
            }

            override fun onLoadError(
                windowIndex: Int,
                mediaPeriodId: MediaSource.MediaPeriodId?,
                loadEventInfo: LoadEventInfo,
                mediaLoadData: MediaLoadData,
                error: IOException,
                wasCanceled: Boolean,
            ) {
                if (mediaLoadData.dataType == C.DATA_TYPE_MEDIA) tracker.takeLastCompleted()
            }
        }
        loadListener = listener
        mediaSource.addEventListener(handler, listener)
        super.prepareSourceInternal()
    }

    override fun releaseSourceInternal() {
        loadListener?.let(mediaSource::removeEventListener)
        loadListener = null
        super.releaseSourceInternal()
    }

    override fun onChildSourceInfoRefreshed(newTimeline: Timeline) {
        childTimeline = newTimeline
        mediaPlaylist = extractVodPlaylist(newTimeline)
        refreshSourceInfo(applyTimelineAdjustments(newTimeline))
    }

    private fun handleLoadCompleted(loadEventInfo: LoadEventInfo, mediaLoadData: MediaLoadData) {
        val playlist = mediaPlaylist?.takeIf { it.hasEndTag && it.durationUs > 0L && it.segments.isNotEmpty() }
        val chunk = if (mediaLoadData.dataType == C.DATA_TYPE_MEDIA && playlist != null) tracker.takeLastCompleted() else null
        if (playlist == null || chunk == null) return

        val declaredStartUs = msToUsOrUnset(mediaLoadData.mediaStartTimeMs)
        val declaredEndUs = msToUsOrUnset(mediaLoadData.mediaEndTimeMs)
        if (chunk.initializedAdjuster) {
            val detectedShiftUs = detectMissingHeadShiftUs(chunk, declaredStartUs, declaredEndUs)
            if (detectedShiftUs != null) {
                applyDetectedShift(detectedShiftUs, declaredStartUs, playlist.durationUs)
            }
        }
        if (isLastPlaylistSegment(loadEventInfo.uri, loadEventInfo.dataSpec.uri, declaredEndUs, playlist)) {
            applyLastSegmentEnd(chunk.estimatedEndUs, playlist.durationUs)
        }
    }

    private fun applyDetectedShift(shiftUs: Long, declaredStartUs: Long, declaredDurationUs: Long) {
        val shiftMs = shiftUs / US_PER_MS
        val newClipStartMs = if (declaredStartUs <= 0L) {
            (requestedClipStartMs - shiftMs).coerceAtLeast(0L)
        } else {
            effectiveClipStartMs
        }
        val minEndUs = newClipStartMs * US_PER_MS + MIN_PLAYABLE_DURATION_US
        val newDurationUs = if (shiftUs > 0L && declaredDurationUs - shiftUs >= minEndUs) {
            declaredDurationUs - shiftUs
        } else {
            C.TIME_UNSET
        }
        // Update ClippingMediaSource start before shortening duration so start never exceeds end.
        if (newClipStartMs != effectiveClipStartMs) {
            effectiveClipStartMs = newClipStartMs
            onClipStartChanged?.invoke(newClipStartMs)
        }
        updateEffectiveDuration(newDurationUs)
        notifyAdjustmentIfChanged(newClipStartMs, shiftMs)
    }

    private fun applyLastSegmentEnd(actualEndUs: Long, declaredDurationUs: Long) {
        val minEndUs = effectiveClipStartMs * US_PER_MS + MIN_PLAYABLE_DURATION_US
        val shortfallUs = declaredDurationUs - actualEndUs
        if (shortfallUs >= MIN_TAIL_SHORTFALL_US && actualEndUs >= minEndUs) {
            val currentDurationUs = if (effectiveDurationUs == C.TIME_UNSET) declaredDurationUs else effectiveDurationUs
            if (abs(actualEndUs - currentDurationUs) > DURATION_UPDATE_HYSTERESIS_US) {
                updateEffectiveDuration(actualEndUs)
            }
        }
    }

    private fun updateEffectiveDuration(targetDurationUs: Long) {
        if (targetDurationUs == effectiveDurationUs) return
        effectiveDurationUs = targetDurationUs
        childTimeline?.let { refreshSourceInfo(applyTimelineAdjustments(it)) }
    }

    private fun notifyAdjustmentIfChanged(clipMs: Long, shiftMs: Long) {
        val adjustment = HlsTimelineAdjustment(clipMs, shiftMs)
        if (adjustment == lastReportedAdjustment) return
        lastReportedAdjustment = adjustment
        val callback = onAdjustment ?: return
        if (Looper.myLooper() == Looper.getMainLooper()) {
            callback(adjustment)
        } else {
            mainHandler.post { callback(adjustment) }
        }
    }

    private fun applyTimelineAdjustments(timeline: Timeline): Timeline {
        if (timeline.windowCount != 1 || timeline.periodCount != 1) return timeline
        val window = timeline.getWindow(0, Timeline.Window())
        val hasKnownDuration = window.positionInFirstPeriodUs == 0L && window.durationUs != C.TIME_UNSET
        val shortenedUs = if (hasKnownDuration && effectiveDurationUs != C.TIME_UNSET && effectiveDurationUs < window.durationUs) {
            effectiveDurationUs
        } else {
            C.TIME_UNSET
        }
        val updatedItem = currentMediaItem
        return if (shortenedUs != C.TIME_UNSET || updatedItem != null) {
            AdjustedTimeline(timeline, shortenedUs, updatedItem)
        } else {
            timeline
        }
    }
}

@OptIn(UnstableApi::class)
private fun extractVodPlaylist(timeline: Timeline): HlsMediaPlaylist? {
    if (timeline.windowCount != 1) return null
    val manifest = timeline.getWindow(0, Timeline.Window()).manifest as? HlsManifest ?: return null
    return manifest.mediaPlaylist
}

private fun msToUsOrUnset(ms: Long): Long = if (ms == C.TIME_UNSET) C.TIME_UNSET else ms * US_PER_MS

@OptIn(UnstableApi::class)
private class AdjustedTimeline(
    timeline: Timeline,
    private val adjustedDurationUs: Long,
    private val adjustedMediaItem: MediaItem?,
) : ForwardingTimeline(timeline) {
    override fun getWindow(windowIndex: Int, window: Window, defaultPositionProjectionUs: Long): Window =
        super.getWindow(windowIndex, window, defaultPositionProjectionUs).apply {
            if (windowIndex == 0) {
                if (adjustedDurationUs != C.TIME_UNSET) {
                    durationUs = adjustedDurationUs
                    if (defaultPositionUs > adjustedDurationUs) {
                        defaultPositionUs = adjustedDurationUs
                    }
                }
                if (adjustedMediaItem != null) {
                    mediaItem = adjustedMediaItem
                }
            }
        }

    override fun getPeriod(periodIndex: Int, period: Period, setIds: Boolean): Period =
        super.getPeriod(periodIndex, period, setIds).apply {
            if (periodIndex == 0 && adjustedDurationUs != C.TIME_UNSET) {
                durationUs = adjustedDurationUs
            }
        }
}

private const val US_PER_MS = 1_000L
private const val MIN_SHIFT_US = 250_000L
private const val SHIFT_MATCH_TOLERANCE_US = 500_000L
private const val MIN_TAIL_SHORTFALL_US = 250_000L
private const val DURATION_UPDATE_HYSTERESIS_US = 150_000L
private const val MIN_PLAYABLE_DURATION_US = 100_000L
private const val LAST_SEGMENT_END_TOLERANCE_US = 50_000L
private const val DEFAULT_FRAME_TAIL_US = 100_000L
private const val MAX_FRAME_TAIL_US = 1_000_000L
