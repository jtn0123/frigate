import { act, render, fireEvent, screen } from "@testing-library/react";
import { beforeEach, expect, it, vi } from "vitest";
import type { ReviewSegment } from "@/types/review";
import Events from "../Events";

type Mark = (rows: ReviewSegment[], selection?: ReviewSegment[]) => void;

const page = vi.hoisted(() => ({
  rows: [] as ReviewSegment[],
  visible: null as ReviewSegment[] | null,
  filter: { after: 100, before: 200 },
  showReviewed: true,
  recording: false,
  error: undefined as Error | undefined,
  broadcast: undefined as { type: string; after: ReviewSegment } | undefined,
  single: vi.fn<(row: ReviewSegment) => void>(),
  post: vi.fn<() => Promise<unknown>>(),
  setTab: vi.fn<(tab: string) => void>(),
  refresh: vi.fn<() => void>(),
  manual: vi.fn<() => void>(),
  notify: vi.fn(),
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
  default: ({
    markItemsAsReviewed,
    currentReviewItems,
    markItemAsReviewed,
    pullLatestData,
    onOpenRecording,
  }: {
    markItemsAsReviewed: Mark;
    currentReviewItems: ReviewSegment[] | null;
    markItemAsReviewed: (row: ReviewSegment) => void;
    pullLatestData: () => void;
    onOpenRecording: () => void;
  }) => {
    page.visible = currentReviewItems;
    page.single.mockImplementation(markItemAsReviewed);
    page.refresh.mockImplementation(pullLatestData);
    page.manual.mockImplementation(onOpenRecording);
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
vi.mock("@/api/ws", () => ({ useFrigateReviews: () => page.broadcast }));
vi.mock("@/api/fork/client", () => ({ useApi: () => ({}) }));
vi.mock("@/hooks/use-allowed-cameras", () => ({ useAllowedCameras: () => [] }));
vi.mock("@/hooks/use-camera-previews", () => ({ useCameraPreviews: () => [] }));
vi.mock("@/hooks/use-date-utils", () => ({ useTimezone: () => "UTC" }));
vi.mock("@/hooks/use-user-persistence", () => ({
  useUserPersistence: () => [page.showReviewed],
}));
vi.mock("@/hooks/use-overlay-state", () => ({
  useOverlayState: (key: string, initial: unknown) =>
    key === "reviewFilter"
      ? [page.filter]
      : [
          key === "recording" && page.recording
            ? { camera: "door", startTime: 110 }
            : initial,
          page.open,
        ],
  useSearchEffect: (key: string, onId: (id: string) => void) => {
    if (key === "tab") page.setTab.mockImplementation(onId);
    if (key === "id") {
      page.openId.mockImplementation((id) => {
        onId(id);
      });
    }
  },
}));
vi.mock("axios", () => ({ default: { get: page.get, post: page.post } }));
vi.mock("sonner", () => ({ toast: { error: page.notify } }));
vi.mock("swr", () => ({
  default: (key: unknown) =>
    typeof key === "function"
      ? {
          data: page.error ? undefined : page.rows,
          error: page.error,
          mutate: page.update,
        }
      : { mutate: page.summary },
}));
vi.mock("@/lib/fork/bulk-actions", async (original) => ({
  ...(await original<typeof import("@/lib/fork/bulk-actions")>()),
  markReviewedWithUndo: page.save,
}));

let view: ReturnType<typeof render>;

beforeEach(() => {
  page.broadcast = undefined;
  page.recording = false;
  page.error = undefined;
  page.showReviewed = true;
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
  view = render(<Events />);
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
  expect(page.update).toHaveBeenCalledTimes(1);
  expect(page.update).not.toHaveBeenCalledWith();
  page.update.mockClear();
  act(() => page.save.mock.lastCall?.[2]());
  expect(page.update).toHaveBeenCalledWith();
  expect(page.summary).toHaveBeenCalledTimes(2);
});

it("shows newly reviewed cards on a fixed day until Undo or refresh", async () => {
  page.showReviewed = false;
  page.save.mockResolvedValue(true);
  view.rerender(<Events />);
  const original = page.rows;
  await act(async () => page.mark(page.rows, page.rows.slice(0, 1)));
  view.rerender(<Events />);
  expect(page.visible?.map((row) => row.id)).toEqual([
    "first",
    "second",
    "active",
  ]);
  expect(page.visible?.[0]?.has_been_reviewed).toBe(true);
  expect(page.update).not.toHaveBeenCalledWith();
  act(() => page.save.mock.lastCall?.[2]());
  expect(page.update).toHaveBeenCalledWith();
  page.rows = original;
  view.rerender(<Events />);
  expect(page.visible?.[0]?.has_been_reviewed).toBe(false);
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

it("does not mark a card until the save succeeds and permits retry on failure", async () => {
  const row = page.rows[0]!;
  page.post
    .mockRejectedValueOnce(new Error("offline"))
    .mockResolvedValueOnce({ status: 200 });
  await act(async () => page.single(row));
  expect(page.notify).toHaveBeenCalled();
  expect(page.update).not.toHaveBeenCalled();
  expect(page.summary).not.toHaveBeenCalled();
  await act(async () => page.single(row));
  expect(page.post).toHaveBeenCalledTimes(2);
  expect(page.rows[0]?.has_been_reviewed).toBe(true);
  expect(row.has_been_reviewed).toBe(false);
});

it("coalesces overlapping preview and click saves and ignores already reviewed rows", async () => {
  page.showReviewed = false;
  view.rerender(<Events />);
  page.post.mockResolvedValue({ status: 200 });
  await act(async () => {
    page.single(page.rows[0]!);
    page.single(page.rows[0]!);
    page.single(page.rows[2]!);
  });
  expect(page.post).toHaveBeenCalledTimes(1);
  expect(page.summary).toHaveBeenCalledTimes(1);
  view.rerender(<Events />);
  expect(page.visible?.[0]).toMatchObject({
    id: "first",
    has_been_reviewed: true,
  });
  act(() => page.refresh());
  expect(page.visible?.map((row) => row.id)).toEqual(["second", "active"]);
});

it("keeps the user's reviewed status when an active segment ends", () => {
  const active = { ...page.rows[3]!, has_been_reviewed: true };
  page.rows = [active];
  page.broadcast = {
    type: "end",
    after: { ...active, end_time: 150, has_been_reviewed: false },
  };
  view.rerender(<Events />);
  expect(page.rows[0]).toEqual({ ...active, end_time: 150 });
  page.rows = [{ ...active, end_time: 151, has_been_reviewed: false }];
  view.rerender(<Events />);
  expect(page.visible).toEqual(page.rows);
});

it("revalidates a fixed day and replaces equal-length rows after an action", () => {
  act(() => page.refresh());
  expect(page.update).toHaveBeenCalledWith();
  page.rows = page.rows.map((row) => ({ ...row, has_been_reviewed: true }));
  view.rerender(<Events />);
  expect(page.visible).toEqual(page.rows);
});

it("uses the tab from the same notification and ignores a slower earlier lookup", async () => {
  let finish: ((response: unknown) => void) | undefined;
  page.get.mockReturnValueOnce(
    new Promise((resolve) => {
      finish = resolve;
    }),
  );
  const response = { status: 200, data: page.rows[0] };
  page.get.mockResolvedValueOnce(response);
  await act(async () => {
    page.openId("older");
    page.setTab("detail");
    page.openId("first");
  });
  await act(async () => finish?.(response));
  expect(page.open).toHaveBeenCalledTimes(1);
  expect(page.open).toHaveBeenCalledWith(
    expect.objectContaining({ timelineType: "detail" }),
    true,
    expect.objectContaining({ timelineType: "detail" }),
  );
});

it("offers retry when a link opens a recording but the review list fails", () => {
  page.recording = true;
  page.error = new Error("offline");
  view.rerender(<Events />);
  fireEvent.click(screen.getByRole("button", { name: "errorState.retry" }));
  expect(page.update).toHaveBeenCalledWith();
});

it("keeps a manual selection when an earlier notification returns", async () => {
  page.get.mockResolvedValue({ status: 200, data: page.rows[0] });
  await act(async () => {
    page.openId("old");
    page.manual();
  });
  expect(page.open).toHaveBeenCalledTimes(1);
});

it("reports failed notifications and ignores failures from a prior page", async () => {
  page.get.mockRejectedValue(new Error("offline"));
  await act(async () => page.openId("first"));
  expect(page.notify).toHaveBeenCalledTimes(1);
  await act(async () => {
    page.openId("second");
    view.unmount();
  });
  expect(page.notify).toHaveBeenCalledTimes(1);
});

it("does not apply a slow preview save to the next camera's grid", async () => {
  let finish: (() => void) | undefined;
  page.post.mockReturnValueOnce(
    new Promise((resolve) => {
      finish = () => resolve({ status: 200 });
    }),
  );
  act(() => page.single(page.rows[0]!));
  page.rows = page.rows.slice(1);
  view.rerender(<Events />);
  await act(async () => finish?.());
  expect(page.update).not.toHaveBeenCalled();
  expect(page.summary).not.toHaveBeenCalled();
});
