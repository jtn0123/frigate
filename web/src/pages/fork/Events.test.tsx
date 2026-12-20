import { act, render } from "@testing-library/react";
import { beforeEach, expect, it, vi } from "vitest";
import type { ReviewSegment } from "@/types/review";
import Events from "../Events";

type Mark = (rows: ReviewSegment[], selection?: ReviewSegment[]) => void;

const page = vi.hoisted(() => ({
  rows: [] as ReviewSegment[],
  mark: vi.fn<Mark>(),
  update: vi.fn<(apply?: (rows: ReviewSegment[]) => ReviewSegment[]) => void>(),
  summary: vi.fn<() => void>(),
  save: vi.fn<
    (ids: string[], reviewed: boolean, undo: () => void) => Promise<boolean>
  >(),
  get: vi.fn<(url: string) => Promise<unknown>>(),
  open: vi.fn<() => void>(),
  openId: vi.fn<(id: string) => void>(),
}));

vi.mock("react-i18next", async (original) => ({
  ...(await original<typeof import("react-i18next")>()),
  useTranslation: () => ({ t: (key: string) => key }),
}));
vi.mock("@/views/events/EventView", () => ({
  default: ({ markItemsAsReviewed }: { markItemsAsReviewed: Mark }) => {
    page.mark.mockImplementation(markItemsAsReviewed);
    return null;
  },
}));
vi.mock("@/views/motion-search/MotionSearchView", () => ({
  default: () => null,
}));
vi.mock("@/views/recording/RecordingView", () => ({
  RecordingView: () => null,
}));
vi.mock("@/api/ws", () => ({ useFrigateReviews: () => undefined }));
vi.mock("@/api/fork/client", () => ({ useApi: () => ({}) }));
vi.mock("@/hooks/use-allowed-cameras", () => ({ useAllowedCameras: () => [] }));
vi.mock("@/hooks/use-camera-previews", () => ({ useCameraPreviews: () => [] }));
vi.mock("@/hooks/use-date-utils", () => ({ useTimezone: () => "UTC" }));
vi.mock("@/hooks/use-user-persistence", () => ({
  useUserPersistence: () => [true],
}));
vi.mock("@/hooks/use-overlay-state", () => ({
  useOverlayState: (key: string, initial: unknown) =>
    key === "reviewFilter"
      ? [{ after: 100, before: 200 }]
      : [initial, page.open],
  useSearchEffect: (key: string, onId: (id: string) => void) => {
    if (key === "id") {
      page.openId.mockImplementation((id) => {
        onId(id);
      });
    }
  },
}));
vi.mock("axios", () => ({ default: { get: page.get } }));
vi.mock("swr", () => ({
  default: (key: unknown) =>
    typeof key === "function"
      ? { data: page.rows, mutate: page.update }
      : { mutate: page.summary },
}));
vi.mock("@/lib/fork/bulk-actions", async (original) => ({
  ...(await original<typeof import("@/lib/fork/bulk-actions")>()),
  markReviewedWithUndo: page.save,
}));

beforeEach(() => {
  page.rows = ["first", "second", "done", "active"].map((id) => ({
    id,
    camera: "door",
    severity: "alert",
    start_time: 110,
    ...(id === "active" ? {} : { end_time: 120 }),
    thumb_path: "",
    has_been_reviewed: id === "done",
    data: {
      detections: [],
      objects: [],
      audio: [],
      zones: [],
      significant_motion_areas: [],
    },
  }));
  page.update.mockImplementation((apply) => {
    if (apply) page.rows = apply(page.rows);
  });
  render(<Events />);
});

it("updates only the selected rows after saving and refreshes a past day on undo", async () => {
  let finish: ((saved: boolean) => void) | undefined;
  page.save.mockReturnValue(
    new Promise((resolve) => {
      finish = resolve;
    }),
  );
  act(() => page.mark(page.rows, page.rows.slice(1, 3)));
  expect(page.save).toHaveBeenCalledWith(
    ["second"],
    true,
    expect.any(Function),
  );
  expect(page.update).not.toHaveBeenCalled();
  await act(async () => finish?.(true));
  expect(page.rows.map((row) => row.has_been_reviewed)).toEqual([
    false,
    true,
    true,
    false,
  ]);
  expect(page.update).toHaveBeenLastCalledWith();
  act(() => page.save.mock.lastCall?.[2]());
  expect(page.update).toHaveBeenLastCalledWith(undefined);
  expect(page.summary).toHaveBeenCalledTimes(2);
});

it("leaves the cache intact when marking finished reviews fails", async () => {
  page.save.mockResolvedValue(false);
  await act(async () => page.mark(page.rows));
  expect(page.save).toHaveBeenCalledWith(
    ["first", "second"],
    true,
    expect.any(Function),
  );
  expect(page.update).not.toHaveBeenCalled();
  expect(page.summary).not.toHaveBeenCalled();
});

it("does not post when every selected review is already reviewed", async () => {
  await act(async () => page.mark(page.rows, page.rows.slice(2, 3)));
  expect(page.save).not.toHaveBeenCalled();
});

it("keeps a notification just after midnight on the recording day", async () => {
  const midnight = new Date(2024, 2, 4).getTime() / 1000;
  page.get.mockResolvedValue({
    status: 200,
    data: { camera: "door", severity: "alert", start_time: midnight + 1 },
  });
  await act(async () => page.openId("first"));
  expect(page.get).toHaveBeenCalledWith("review/first");
  expect(page.open).toHaveBeenCalledWith(
    expect.objectContaining({ camera: "door", startTime: midnight }),
    true,
    {
      reviewFilter: {
        after: midnight,
        before: new Date(2024, 2, 4, 23, 59, 59, 999).getTime() / 1000,
      },
    },
  );
});
