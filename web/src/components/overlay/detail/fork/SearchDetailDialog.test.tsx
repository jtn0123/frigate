import "@testing-library/jest-dom/vitest";
import {
  act,
  fireEvent,
  render,
  screen,
  waitFor,
} from "@testing-library/react";
import axios from "axios";
import { afterEach, beforeEach, expect, it, vi } from "vitest";
import type { SearchResult } from "@/types/search";
import { TooltipProvider } from "@/components/ui/tooltip";
import SearchDetailDialog from "../SearchDetailDialog";

const mock = vi.hoisted(() => ({
  admin: true,
  mutate: vi.fn<(key: unknown, update: (data: unknown) => unknown) => void>(),
  update: vi.fn(),
  toast: vi.fn(),
}));

vi.mock("react-zoom-pan-pinch", () => ({
  TransformComponent: ({ children }: React.PropsWithChildren) => children,
  TransformWrapper: ({ children }: React.PropsWithChildren) => children,
}));
vi.mock("@/api", () => ({ useApiHost: () => "/" }));
vi.mock("@/api/ws", () => ({ useAudioTranscriptionProcessState: () => ({}) }));
vi.mock("swr", () => ({
  default: () => ({
    data: {
      cameras: {
        front: {
          objects: { genai: { enabled: true } },
          audio_transcription: { enabled: true },
        },
      },
      ui: {},
      plus: { enabled: true },
    },
  }),
}));
vi.mock("sonner", () => ({
  toast: { success: mock.toast, error: mock.toast },
}));
vi.mock("react-i18next", async (original) => ({
  ...(await original<typeof import("react-i18next")>()),
  useTranslation: () => ({ t: (key: string) => key, i18n: { language: "en" } }),
  Trans: ({ children }: React.PropsWithChildren) => children,
}));
vi.mock("@/hooks/use-is-admin", () => ({ useIsAdmin: () => mock.admin }));
vi.mock("@/hooks/use-date-utils", () => ({
  useFormattedTimestamp: () => "",
  use24HourTime: () => true,
}));
vi.mock("@/hooks/use-global-mutate", () => ({ default: () => mock.mutate }));
vi.mock("@/context/detail-stream-context", () => ({
  DetailStreamProvider: ({ children }: React.PropsWithChildren) => children,
}));
vi.mock("@/components/fork/explore/SeenElsewhere", () => ({
  default: () => null,
}));
vi.mock("@/components/fork/classification/ExploreSuggestion", () => ({
  default: () => null,
}));
vi.mock("@/components/fork/ShareClipButton", () => ({ default: () => null }));
vi.mock("@/components/fork/EventSummaryHeader", () => ({
  default: () => null,
}));
vi.mock("@/components/camera/FriendlyNameLabel", () => ({
  CameraNameLabel: () => null,
}));
vi.mock("@/components/player/GenericVideoPlayer", () => ({
  GenericVideoPlayer: () => null,
}));
vi.mock("@/components/overlay/dialog/TextEntryDialog", () => ({
  default: () => null,
}));
vi.mock("@/components/overlay/dialog/AttributeSelectDialog", () => ({
  default: () => null,
}));
vi.mock("../DetailActionsMenu", () => ({ default: () => null }));
vi.mock("../TrackingDetails", () => ({ TrackingDetails: () => null }));
vi.mock("../AnnotationSettingsPane", () => ({
  AnnotationSettingsPane: () => null,
}));
vi.mock("@/utils/i18n", () => ({
  getTranslatedLabel: (label: string) => label,
}));

function details(
  id = "one",
  description = "original",
  overrides: Partial<SearchResult> = {},
) {
  const search = {
    id,
    camera: "front",
    start_time: 1,
    end_time: 2,
    label: "speech",
    has_clip: true,
    data: { type: "object", description },
    ...overrides,
  } as SearchResult;
  return (
    <TooltipProvider>
      <SearchDetailDialog
        enableHistoryBack={false}
        page="snapshot"
        search={search}
        setSearch={mock.update}
        setSearchPage={vi.fn()}
        setInputFocused={vi.fn()}
      />
    </TooltipProvider>
  );
}

function edit() {
  fireEvent.click(screen.getByLabelText("button.edit"));
  fireEvent.change(screen.getByRole("textbox"), { target: { value: "draft" } });
}

beforeEach(() => {
  mock.admin = true;
  vi.clearAllMocks();
});
afterEach(() => {
  vi.restoreAllMocks();
});

it("keeps the draft on refresh and shows the latest saved description on cancel", () => {
  const { rerender } = render(details());
  edit();
  rerender(details("one", "regenerated"));
  expect(screen.getByRole("textbox")).toHaveValue("draft");
  fireEvent.click(screen.getByLabelText("button.cancel"));
  expect(screen.getByText("regenerated")).toBeVisible();
});

it("never carries the previous event's editor into the next event", () => {
  const { rerender } = render(details());
  edit();
  rerender(details("two", "second"));
  expect(screen.queryByRole("textbox")).toBeNull();
  expect(screen.getByText("second")).toBeVisible();
});

it("saves once, updates cached results, and leaves the newly selected event open", async () => {
  let finish!: () => void;
  const post = vi.spyOn(axios, "post").mockImplementation(
    () =>
      new Promise((resolve) => {
        finish = () => resolve({ status: 200 });
      }),
  );
  const { rerender } = render(details());
  edit();
  const save = screen.getByLabelText("button.save");
  fireEvent.click(save);
  expect(save).toBeDisabled();
  fireEvent.click(save);
  expect(post).toHaveBeenCalledOnce();
  expect(post).toHaveBeenCalledWith("events/one/description", {
    description: "draft",
  });
  rerender(details("two", "second"));
  await act(async () => finish());
  expect(mock.update).not.toHaveBeenCalled();
  expect(mock.mutate).toHaveBeenCalledOnce();
  const update = mock.mutate.mock.calls[0]?.[1];
  if (!update) throw new Error("Missing cache update");
  const event = { id: "one", data: { description: "original" } };
  const other = { id: "two", data: { description: "second" } };
  expect(update([[event, other]])).toEqual([
    [{ id: "one", data: { description: "draft" } }, other],
  ]);
  expect(update([event])).toEqual([
    { id: "one", data: { description: "draft" } },
  ]);
  expect(update(event)).toBe(event);
});

it("keeps failed changes available for retry", async () => {
  const post = vi
    .spyOn(axios, "post")
    .mockRejectedValueOnce(new Error("offline"))
    .mockResolvedValueOnce({ status: 200 });
  render(details());
  edit();
  fireEvent.click(screen.getByLabelText("button.save"));
  await waitFor(() =>
    expect(screen.getByLabelText("button.save")).toBeEnabled(),
  );
  expect(screen.getByRole("textbox")).toHaveValue("draft");
  fireEvent.click(screen.getByLabelText("button.save"));
  await waitFor(() => expect(mock.update).toHaveBeenCalledOnce());
  expect(post).toHaveBeenCalledTimes(2);
  expect(screen.queryByRole("textbox")).toBeNull();
});

it("hides admin-only description actions from viewers and handles missing cameras", () => {
  mock.admin = false;
  const { rerender } = render(details());
  expect(screen.queryByLabelText("button.edit")).toBeNull();
  expect(screen.queryByLabelText("details.button.regenerate.label")).toBeNull();
  expect(
    screen.queryByLabelText("itemMenu.audioTranscription.label"),
  ).toBeNull();
  mock.admin = true;
  rerender(details("one", "saved text", { camera: "removed" }));
  expect(screen.getByText("saved text")).toBeVisible();
  expect(screen.queryByLabelText("details.button.regenerate.label")).toBeNull();
});

it("keeps a Plus upload pending when the event refreshes", async () => {
  let finish!: () => void;
  const post = vi.spyOn(axios, "post").mockImplementation(
    () =>
      new Promise((resolve) => {
        finish = () => resolve({ status: 200, data: { success: true } });
      }),
  );
  const { rerender } = render(
    details("one", "original", { has_snapshot: true }),
  );
  fireEvent.click(screen.getByLabelText("button.yes"));
  rerender(details("one", "refreshed", { has_snapshot: true }));
  expect(screen.queryByLabelText("button.yes")).toBeNull();
  await act(async () => finish());
  expect(post).toHaveBeenCalledOnce();
  expect(screen.getByText("explore.plus.review.state.submitted")).toBeVisible();
});
