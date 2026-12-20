import "@testing-library/jest-dom/vitest";
import {
  act,
  fireEvent,
  render,
  screen,
  waitFor,
  within,
} from "@testing-library/react";
import { BrowserRouter } from "react-router-dom";
import { afterEach, beforeEach, expect, it, vi } from "vitest";
import type { Export, ExportCase } from "@/types/export";
import Exports from "../Exports";

const page = vi.hoisted(() => ({
  refresh: vi.fn<() => Promise<void>>(),
  loadingJobs: false,
  admin: true,
  exports: [] as Export[],
  post: vi.fn<(url: string, payload: unknown) => Promise<unknown>>(),
  remove: vi.fn<(url: string, payload: unknown) => Promise<unknown>>(),
  jobs: [] as { id: string; camera: string }[],
}));

vi.mock("react-i18next", async (original) => ({
  ...(await original<typeof import("react-i18next")>()),
  useTranslation: () => ({ t: (key: string) => key }),
}));
vi.mock("@/hooks/fork/use-managed-read", () => ({
  useManagedRead: (key: string) => ({
    data:
      key === "cases"
        ? [{ id: "case", name: "Delivery", created_at: 123 }]
        : page.exports,
    mutate: page.refresh,
  }),
}));
vi.mock("@/hooks/use-history-back", () => ({ useHistoryBack: vi.fn() }));
vi.mock("@/hooks/use-is-admin", () => ({ useIsAdmin: () => page.admin }));
vi.mock("@/hooks/use-api-filter", () => ({ useApiFilterArgs: () => [] }));
vi.mock("@/hooks/use-date-utils", () => ({
  useTimeFormat: () => "24hour",
  useFormattedTimestamp: () => "",
}));
vi.mock("@/api/ws", () => ({ useJobStatus: () => ({ payload: null }) }));
vi.mock("@/api/fork/client", () => ({ useApi: () => ({}) }));
vi.mock("swr", () => ({
  default: () => ({
    data: page.jobs,
    mutate: vi.fn(),
    isLoading: page.loadingJobs,
  }),
}));
vi.mock("axios", () => ({ default: { post: page.post, delete: page.remove } }));
vi.mock("@/components/ui/sonner", () => ({ Toaster: () => null }));
vi.mock("@/components/filter/ExportActionGroup", () => ({
  default: () => null,
}));
vi.mock("@/components/filter/ExportFilterGroup", () => ({
  default: () => null,
}));
vi.mock("@/components/overlay/dialog/OptionAndInputDialog", () => ({
  default: () => null,
}));
vi.mock("@/components/card/ExportCard", () => ({
  CaseCard: ({
    exportCase,
    onSelect,
  }: {
    exportCase: ExportCase;
    onSelect: () => void;
  }) => <button onClick={onSelect}>{exportCase.name}</button>,
  ExportCard: ({ exportedRecording }: { exportedRecording: Export }) => (
    <span>{exportedRecording.name}</span>
  ),
  ActiveExportJobCard: () => null,
}));

const clip = {
  id: "driveway",
  name: "Driveway",
  camera: "front",
  date: 123,
  video_path: "driveway.mp4",
  thumb_path: "",
  in_progress: false,
};

beforeEach(() => {
  page.refresh.mockReset().mockResolvedValue(undefined);
  page.loadingJobs = false;
  page.admin = true;
  page.jobs = [];
  page.exports = [clip];
  page.post.mockReset();
  page.remove.mockReset();
});

afterEach(() => window.history.replaceState(null, "", "/"));

function renderLibrary() {
  return render(<Exports />, { wrapper: BrowserRouter });
}

function click(name: string) {
  fireEvent.click(screen.getByRole("button", { name }));
}

it("keeps library and case searches separate and distinguishes no matches from an empty case", () => {
  page.exports = [{ ...clip, export_case_id: "case" }];
  renderLibrary();
  const search = screen.getByPlaceholderText("search");
  fireEvent.change(search, { target: { value: "delivery" } });
  click("Delivery");
  expect(search).toHaveValue("");
  expect(screen.getByText("Driveway")).toBeVisible();
  fireEvent.change(search, { target: { value: "garage" } });
  expect(screen.getByText("noExports")).toBeVisible();
  click("label.back");
  expect(search).toHaveValue("delivery");
  click("Delivery");
  expect(screen.getByText("Driveway")).toBeVisible();
});

it("offers no assignment action or instructions to a viewer", () => {
  page.admin = false;
  renderLibrary();
  click("Delivery");
  expect(screen.getByText("caseView.emptyTitle")).toBeVisible();
  expect(screen.queryByText("caseView.emptyDescription")).toBeNull();
  expect(
    screen.queryByRole("button", { name: "toolbar.addExport" }),
  ).toBeNull();
});

it("does not offer unfinished clips as available in an empty case", () => {
  page.exports = [{ ...clip, in_progress: true }];
  renderLibrary();
  click("Delivery");
  expect(screen.getByText("caseView.emptyDescriptionNoExports")).toBeVisible();
});

it("keeps a deep link pending until the HTTP row is ready for playback", async () => {
  window.history.replaceState(null, "", "/export?id=driveway");
  page.exports = [{ ...clip, in_progress: true }];
  const view = renderLibrary();
  expect(screen.queryByRole("dialog")).toBeNull();
  expect(window.location.search).toBe("?id=driveway");
  // An old jobs snapshot can outlive the completed export.
  page.jobs = [{ id: clip.id, camera: clip.camera }];
  page.exports = [clip];
  view.rerender(<Exports />);
  expect(await screen.findByRole("dialog", { name: "Driveway" })).toBeVisible();
  await waitFor(() => expect(window.location.search).toBe(""));
});

it("waits for the HTTP refresh after a linked job leaves the queue", async () => {
  let finish: (() => void) | undefined;
  page.refresh.mockReturnValueOnce(
    new Promise((resolve) => {
      finish = resolve;
    }),
  );
  window.history.replaceState(null, "", "/export?id=driveway");
  page.exports = [];
  page.loadingJobs = true;
  const view = renderLibrary();
  expect(window.location.search).toBe("?id=driveway");
  page.loadingJobs = false;
  page.jobs = [{ id: clip.id, camera: clip.camera }];
  view.rerender(<Exports />);
  page.jobs = [];
  view.rerender(<Exports />);
  expect(window.location.search).toBe("?id=driveway");
  page.exports = [clip];
  await act(async () => finish?.());
  expect(await screen.findByRole("dialog", { name: "Driveway" })).toBeVisible();
  await waitFor(() => expect(window.location.search).toBe(""));
});

it("consumes an unknown export ID without opening the player", async () => {
  window.history.replaceState(null, "", "/export?id=missing");
  renderLibrary();
  await waitFor(() => expect(window.location.search).toBe(""));
  expect(screen.queryByRole("dialog")).toBeNull();
});

it("discards the cancelled draft and submits a new case only once", async () => {
  let finish: (() => void) | undefined;
  page.post.mockReturnValue(
    new Promise((resolve) => {
      finish = () => resolve({ data: { id: "case" } });
    }),
  );
  renderLibrary();
  click("toolbar.newCase");
  const name = () => screen.getByPlaceholderText("caseEditor.namePlaceholder");
  fireEvent.change(name(), { target: { value: "Discard" } });
  click("button.cancel");
  click("toolbar.newCase");
  expect(name()).toHaveValue("");
  fireEvent.change(name(), { target: { value: "Delivery" } });
  const dialog = within(screen.getByRole("dialog"));
  const save = dialog.getByRole("button", { name: "toolbar.newCase" });
  fireEvent.click(save);
  fireEvent.click(save);
  fireEvent.keyDown(name(), { key: "Escape" });
  expect(name()).toBeDisabled();
  expect(dialog.getByRole("button", { name: "button.cancel" })).toBeDisabled();
  expect(page.post).toHaveBeenCalledTimes(1);
  await act(async () => finish?.());
  expect(screen.queryByRole("dialog")).toBeNull();
});

it("locks the delete choice until the case deletion finishes", async () => {
  let finish: (() => void) | undefined;
  page.remove.mockReturnValue(
    new Promise((resolve) => {
      finish = () => resolve({});
    }),
  );
  renderLibrary();
  click("Delivery");
  click("toolbar.deleteCase");
  fireEvent.click(screen.getByRole("switch"));
  click("button.delete");
  click("button.delete");
  expect(screen.getByRole("switch")).toBeDisabled();
  expect(screen.getByRole("button", { name: "button.cancel" })).toBeDisabled();
  expect(page.remove).toHaveBeenCalledTimes(1);
  expect(page.remove).toHaveBeenCalledWith("cases/case", {
    params: { delete_exports: true },
  });
  await act(async () => finish?.());
  expect(screen.queryByRole("alertdialog")).toBeNull();
});

it("keeps the assignment and its selection locked until the request finishes", async () => {
  let finish: (() => void) | undefined;
  page.post.mockReturnValue(
    new Promise((resolve) => {
      finish = () => resolve({});
    }),
  );
  renderLibrary();
  click("Delivery");
  fireEvent.click(screen.getByLabelText("toolbar.addExport"));
  const item = screen.getByRole("button", { name: /Driveway/ });
  fireEvent.click(item);
  const add = screen.getByRole("button", { name: "addExportDialog.addButton" });
  fireEvent.click(add);
  fireEvent.click(add);
  fireEvent.click(item);
  fireEvent.keyDown(item, { key: "Escape" });
  expect(item).toBeDisabled();
  expect(item).toHaveAttribute("aria-pressed", "true");
  expect(screen.getByRole("textbox")).toBeDisabled();
  expect(screen.getByRole("button", { name: "button.cancel" })).toBeDisabled();
  expect(page.post).toHaveBeenCalledTimes(1);
  expect(page.post).toHaveBeenCalledWith("exports/reassign", {
    ids: [clip.id],
    export_case_id: "case",
  });
  await act(async () => finish?.());
  expect(screen.queryByRole("dialog")).toBeNull();
});
