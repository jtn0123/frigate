/**
 * Fork: the motion layer of the summary timeline (UI174, upstream #25034).
 *
 * Upstream draws it inside SummaryTimeline. This fork's SummaryTimeline has its
 * own keyboard and drag handling, so the drawing is kept apart from it.
 */

import { useEffect, useRef } from "react";
import { motionRows, type MotionSummaryStripProps } from "./motion-rows";

export default function MotionSummaryStrip({
  timelineStart,
  timelineEnd,
  motionData,
  motionScale,
}: Readonly<MotionSummaryStripProps>) {
  const canvasRef = useRef<HTMLCanvasElement>(null);

  useEffect(() => {
    const canvas = canvasRef.current;
    const ctx = canvas?.getContext("2d");

    if (!canvas || !ctx) {
      return;
    }

    const draw = () => {
      const { clientWidth: width, clientHeight: height } = canvas;
      const dpr = window.devicePixelRatio || 1;
      canvas.width = width * dpr;
      canvas.height = height * dpr;
      ctx.setTransform(dpr, 0, 0, dpr, 0, 0);
      ctx.clearRect(0, 0, width, height);

      const rows = motionRows(
        { timelineStart, timelineEnd, motionData, motionScale },
        height,
      );
      const rowHeight = height / rows.length;
      const color = getComputedStyle(document.documentElement)
        .getPropertyValue("--severity_significant_motion")
        .trim();

      rows.forEach((intensity, row) => {
        if (intensity > 0) {
          ctx.fillStyle = `hsl(${color} / ${intensity})`;
          ctx.fillRect(0, row * rowHeight, width, Math.ceil(rowHeight));
        }
      });
    };

    draw();
    const resizeObserver = new ResizeObserver(draw);
    resizeObserver.observe(canvas);

    return () => resizeObserver.disconnect();
  }, [timelineStart, timelineEnd, motionData, motionScale]);

  return (
    <canvas
      ref={canvasRef}
      aria-hidden
      data-testid="motion-summary"
      className="pointer-events-none absolute inset-0 size-full"
    />
  );
}
