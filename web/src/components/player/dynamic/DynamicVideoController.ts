import { Recording } from "@/types/record";
import { DynamicPlayback } from "@/types/playback";
import { PreviewController } from "../PreviewController";
import { TimeRange, TrackingDetailsSequence } from "@/types/timeline";
import {
  calculateInpointOffset,
  calculateSeekPosition,
  playWithTemporaryMuteFallback,
} from "@/utils/videoUtil";

type PlayerMode = "playback" | "scrubbing";

// how long a seek may wait for its `seeked` event before playback starts
// anyway; long enough that a normally completing seek always wins
const SEEK_PLAY_FALLBACK_MS = 1000;

export class DynamicVideoController {
  // main state
  public camera = "";
  private playerController: HTMLVideoElement;
  private previewController: PreviewController;
  private setNoRecording: (noRecs: boolean) => void;
  private setFocusedItem: (timeline: TrackingDetailsSequence) => void;
  private playerMode: PlayerMode = "playback";

  // playback
  private recordings: Recording[] = [];
  private timeRange: TimeRange = { after: 0, before: 0 };
  private inpointOffset: number = 0;
  private annotationOffset: number;
  private pendingSeek: (() => void) | undefined;

  constructor(
    camera: string,
    playerController: HTMLVideoElement,
    previewController: PreviewController,
    annotationOffset: number,
    defaultMode: PlayerMode,
    setNoRecording: (noRecs: boolean) => void,
    setFocusedItem: (timeline: TrackingDetailsSequence) => void,
  ) {
    this.camera = camera;
    this.playerController = playerController;
    this.previewController = previewController;
    this.annotationOffset = annotationOffset;
    this.playerMode = defaultMode;
    this.setNoRecording = setNoRecording;
    this.setFocusedItem = setFocusedItem;
  }

  newPlayback(newPlayback: DynamicPlayback) {
    this.recordings = newPlayback.recordings;
    this.timeRange = newPlayback.timeRange;
    this.inpointOffset = calculateInpointOffset(
      this.timeRange.after,
      this.recordings[0],
    );
  }

  cancelPendingPlay() {
    this.pendingSeek?.();
  }

  play() {
    this.cancelPendingPlay();
    // A pause or source change can interrupt play before it resolves.
    void playWithTemporaryMuteFallback(this.playerController).catch(
      () => undefined,
    );
  }

  pause() {
    this.cancelPendingPlay();
    this.playerController.pause();
  }

  isPlaying(): boolean {
    return !this.playerController.paused && !this.playerController.ended;
  }

  seekToTimestamp(time: number, play: boolean = false) {
    // a seek outside the current playback window is a no-op: the view
    // moves its anchor and chunk on such seeks, and the rebuilt source
    // resumes at the anchor (startPosition plus the post-load seek).
    // Seeking here would only reposition the outgoing source's media
    if (time < this.timeRange.after || time > this.timeRange.before) {
      return;
    }

    if (this.playerMode != "playback") {
      this.playerMode = "playback";
    }

    // fork (UI89): a time before the chunk's first segment plays from that
    // segment, as a time in a gap plays from the next one
    const firstStart = this.recordings.at(0)?.start_time;
    const seekSeconds = calculateSeekPosition(
      firstStart !== undefined && time < firstStart ? firstStart : time,
      this.recordings,
      this.inpointOffset,
    );

    if (seekSeconds === undefined) {
      this.pause();
      this.setNoRecording(true);
      return;
    }
    this.setNoRecording(false);

    if (this.playerController.currentTime === seekSeconds) {
      // seeking to the current position fires no seeked event, so apply
      // the play intent directly (this includes position 0, which the
      // player sits at before its first seek)
      if (play) {
        this.play();
      } else {
        this.pause();
      }
      return;
    }

    this.playerController.currentTime = seekSeconds;

    if (play) {
      void this.waitAndPlay();
    } else {
      this.pause();
    }
  }

  waitAndPlay() {
    // Only the latest seek can resume playback. A second seek can complete
    // before the first one ever produces its own seeked event.
    this.cancelPendingPlay();
    return new Promise<void>((resolve) => {
      let fallback: NodeJS.Timeout | undefined;
      const video = this.playerController;
      const finish = () => {
        clearTimeout(fallback);
        video.removeEventListener("seeked", resume);
        video.removeEventListener("pause", finish);
        this.pendingSeek = undefined;
        resolve();
      };
      const resume = () => {
        finish();
        this.play();
      };
      this.pendingSeek = finish;
      video.addEventListener("seeked", resume);
      // HLS controls can pause the element directly. If it is already
      // paused, a queued pause event belongs to an earlier action.
      if (!video.paused) {
        video.addEventListener("pause", finish);
      }

      // iOS ManagedMediaSource pauses hls.js buffering, so `seeked` may
      // never fire; playing is what prompts WebKit to resume streaming
      if ("ManagedMediaSource" in window) {
        fallback = setTimeout(resume, SEEK_PLAY_FALLBACK_MS);
      }
    });
  }

  seekToTimelineItem(timeline: TrackingDetailsSequence) {
    this.pause();
    this.seekToTimestamp(timeline.timestamp + this.annotationOffset);
    this.setFocusedItem(timeline);
  }

  getProgress(playerTime: number): number {
    // take a player time in seconds and convert to timestamp in timeline
    const recordings = this.recordings || [];
    let totalTime = 0;
    for (const segment of recordings) {
      if (totalTime + segment.duration > playerTime) {
        // playlist media from before the span's wall start (keyframe
        // back-snap lead-in) clamps to the span start
        const wallLength = segment.end_time - segment.start_time;
        const leadIn = Math.max(0, segment.duration - wallLength);
        return (
          segment.start_time + Math.max(0, playerTime - totalTime - leadIn)
        );
      }
      totalTime += segment.duration;
    }

    // past the modeled total: clamp to the covered end rather than
    // reporting wall-clock zero
    return recordings.length > 0
      ? recordings[recordings.length - 1].end_time
      : 0;
  }

  scrubToTimestamp(time: number, saveIfNotReady: boolean = false) {
    const scrubResult = this.previewController.scrubToTimestamp(time);

    if (!scrubResult && saveIfNotReady) {
      this.previewController.setNewPreviewStartTime(time);
    }

    // pause even when no preview can render this range: a hidden player
    // left running reports stale times once the drag releases, bouncing
    // the handlebar back and sometimes swallowing the release seek
    if (this.playerMode != "scrubbing") {
      this.playerMode = "scrubbing";
      this.pause();
    }
  }

  hasRecordingAtTime(time: number): boolean {
    if (!this.recordings || this.recordings.length == 0) {
      return false;
    }

    return this.recordings.some(
      (segment) => segment.start_time <= time && segment.end_time >= time,
    );
  }
}

export default typeof DynamicVideoController;
