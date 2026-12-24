import { createRef } from "react";
import { render, screen } from "@testing-library/react";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import type { MotionData } from "@/types/review";
import { SummaryTimeline } from "../SummaryTimeline";
import MotionSummaryStrip from "./MotionSummaryStrip";
import { motionRows } from "./motion-rows";

vi.mock("react-i18next", () => ({
  useTranslation: () => ({ t: (key: string) => key }),
}));

const sample = (start_time: number, motion?: number) =>
  ({ start_time, motion, camera: "front" }) as MotionData;
const range = { timelineStart: 400, timelineEnd: 0, motionScale: 10 };

describe("motionRows", () => {
  it("averages motion over each row, newest first", () => {
    // 4 rows of 100 seconds, 10 samples each
    const motionData = [
      sample(395, 100),
      sample(305, 100),
      ...Array.from({ length: 10 }, (_, i) => sample(1 + i * 10, 100)),
    ];

    expect(motionRows({ ...range, motionData }, 4)).toEqual([0.2, 0, 0, 1]);
  });

  it("never draws rows thinner than one sample", () => {
    expect(motionRows({ ...range, motionData: [] }, 1000)).toHaveLength(40);
  });

  it("leaves out samples outside the range or without motion", () => {
    const motionData = [sample(500, 50), sample(-10, 50), sample(50)];

    expect(motionRows({ ...range, motionData }, 4)).toEqual([0, 0, 0, 0]);
  });

  it("has nothing to draw without a range or a height", () => {
    expect(motionRows({ ...range, motionData: [] }, 0)).toEqual([]);
    expect(
      motionRows({ ...range, timelineEnd: 400, motionData: [] }, 4),
    ).toEqual([]);
  });
});

describe("the motion layer", () => {
  const ctx = { setTransform: vi.fn(), clearRect: vi.fn(), fillRect: vi.fn() };
  const observe = vi.fn();
  const disconnect = vi.fn();

  beforeEach(() => {
    vi.stubGlobal(
      "ResizeObserver",
      class {
        observe = observe;
        disconnect = disconnect;
      },
    );
    vi.spyOn(HTMLCanvasElement.prototype, "getContext").mockReturnValue(
      ctx as never,
    );
    vi.spyOn(HTMLElement.prototype, "clientHeight", "get").mockReturnValue(4);
    vi.spyOn(HTMLElement.prototype, "clientWidth", "get").mockReturnValue(10);
    ctx.fillRect.mockClear();
  });

  afterEach(() => {
    vi.restoreAllMocks();
    vi.unstubAllGlobals();
  });

  it("draws only the rows that have motion", () => {
    const { unmount } = render(
      <MotionSummaryStrip {...range} motionData={[sample(50, 80)]} />,
    );

    expect(ctx.fillRect.mock.calls).toEqual([[0, 3, 10, 1]]);
    unmount();
    expect(disconnect).toHaveBeenCalled();
  });

  it("appears in the summary timeline only when given motion", () => {
    const props = {
      reviewTimelineRef: createRef<HTMLDivElement>(),
      timelineStart: 400,
      timelineEnd: 0,
      segmentDuration: 20,
    };
    const { rerender } = render(<SummaryTimeline {...props} />);
    expect(screen.queryByTestId("motion-summary")).toBeNull();

    rerender(<SummaryTimeline {...props} motionData={[]} motionScale={10} />);
    expect(screen.queryByTestId("motion-summary")).not.toBeNull();
  });
});
