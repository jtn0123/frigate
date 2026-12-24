/** Fork: rows of the motion layer in the summary timeline (UI174). */

import type { MotionData } from "@/types/review";

export type MotionSummaryStripProps = {
  /** Newest time shown, at the top */
  timelineStart: number;
  /** Oldest time shown, at the bottom */
  timelineEnd: number;
  /** Bins without motion are absent */
  motionData: MotionData[];
  /** Seconds that each entry of motionData covers */
  motionScale: number;
};

/**
 * Mean motion for each row of the strip, from 0 to 1, newest first.
 */
export function motionRows(
  {
    timelineStart,
    timelineEnd,
    motionData,
    motionScale,
  }: MotionSummaryStripProps,
  height: number,
): number[] {
  const duration = timelineStart - timelineEnd;

  if (duration <= 0 || height <= 0 || motionScale <= 0) {
    return [];
  }

  const rows = Math.max(
    1,
    Math.min(Math.floor(height), Math.ceil(duration / motionScale)),
  );
  const sums = new Array<number>(rows).fill(0);

  motionData.forEach((item) => {
    const row = Math.floor(
      ((timelineStart - item.start_time) / duration) * rows,
    );

    if (row >= 0 && row < rows) {
      sums[row] = (sums[row] ?? 0) + (item.motion ?? 0);
    }
  });

  const samplesPerRow = duration / rows / motionScale;
  return sums.map((sum) => Math.min(1, sum / (100 * samplesPerRow)));
}
