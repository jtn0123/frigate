import { fireEvent, render, screen, waitFor } from "@testing-library/react";
import { useState, type ReactNode } from "react";
import { expect, it, vi } from "vitest";
import type { TimeRange } from "@/types/timeline";
import type { ExportMode } from "@/types/filter";
import MobileReviewSettingsDrawer from "../MobileReviewSettingsDrawer";

const post = vi.hoisted(() => vi.fn().mockResolvedValue({ data: {} }));
vi.mock("axios", () => ({ default: { post } }));
vi.mock("sonner", () => ({ toast: { success: vi.fn(), error: vi.fn() } }));
vi.mock("@/hooks/use-is-admin", () => ({ useIsAdmin: () => true }));
vi.mock("react-router-dom", () => ({ useNavigate: () => vi.fn() }));
vi.mock("react-i18next", async (original) => ({
  ...(await original<typeof import("react-i18next")>()),
  useTranslation: () => ({ t: (key: string) => key }),
}));
vi.mock("react-device-detect", async (original) => ({
  ...(await original<typeof import("react-device-detect")>()),
  isMobile: true,
  isDesktop: false,
}));
vi.mock("../SaveExportOverlay", () => ({ default: () => null }));
vi.mock("../ReviewActivityCalendar", () => ({ default: () => null }));
vi.mock("../../filter/ReviewFilterGroup", () => ({
  GeneralFilterContent: () => null,
}));
vi.mock("../../player/QualitySelector", () => ({
  QualitySelectorContent: () => null,
}));
vi.mock("../DebugReplayDialog", () => ({ SaveDebugReplayOverlay: () => null }));
vi.mock("../ShareTimestampDialog", () => ({
  ShareTimestampContent: () => null,
}));
vi.mock("../../ui/drawer", () => ({
  Drawer: ({
    open,
    children,
    onOpenChange,
  }: {
    open: boolean;
    children: ReactNode;
    onOpenChange: (open: boolean) => void;
  }) =>
    open ? (
      <>
        {children}
        <button onClick={() => onOpenChange(false)}>dismiss</button>
      </>
    ) : (
      <>{children}</>
    ),
  DrawerContent: ({ children }: { children: ReactNode }) => <>{children}</>,
  DrawerTitle: () => null,
  DrawerTrigger: ({ children }: { children: ReactNode }) => <>{children}</>,
}));
vi.mock("../ExportDialog", () => ({
  ExportPreviewDialog: () => null,
  ExportContent: ({
    name,
    setName,
    onStartExport,
    onCancel,
  }: {
    name: string;
    setName: (name: string) => void;
    onStartExport: () => Promise<boolean>;
    onCancel: () => void;
  }) => (
    <>
      <input value={name} onChange={(e) => setName(e.target.value)} />
      <button onClick={() => void onStartExport()}>save</button>
      <button onClick={onCancel}>cancel</button>
    </>
  ),
}));

function MobileExport() {
  const [range, setRange] = useState<TimeRange>();
  const [mode, setMode] = useState<ExportMode>("none");
  return (
    <>
      <output>{mode}</output>
      <MobileReviewSettingsDrawer
        camera="front"
        latestTime={7200}
        earliestTime={0}
        currentTime={3600}
        features={["export"]}
        allLabels={[]}
        allZones={[]}
        onUpdateFilter={vi.fn()}
        showExportPreview={false}
        setShowExportPreview={vi.fn()}
        {...(range ? { range } : {})}
        setRange={setRange}
        mode={mode}
        setMode={setMode}
      />
    </>
  );
}

it("initializes the advertised last hour, queues it, and closes the drawer", async () => {
  render(<MobileExport />);
  fireEvent.click(screen.getByRole("button", { name: "filters" }));
  fireEvent.click(screen.getByText("export"));
  fireEvent.click(screen.getByText("save"));
  await waitFor(() => expect(screen.getByText("none")).toBeTruthy());
  expect(post).toHaveBeenCalledWith(
    "export/front/start/3600/end/7200",
    expect.objectContaining({ stream: "auto" }),
  );
  expect(screen.queryByText("save")).toBeNull();
});

it.each(["cancel", "dismiss"])(
  "discards the name and range on %s",
  (action) => {
    render(<MobileExport />);
    fireEvent.click(screen.getByRole("button", { name: "filters" }));
    fireEvent.click(screen.getByText("export"));
    fireEvent.change(screen.getByRole("textbox"), {
      target: { value: "Old clip" },
    });
    fireEvent.click(screen.getByText(action));
    expect(screen.getByText("none")).toBeTruthy();
    if (action === "dismiss")
      fireEvent.click(screen.getByRole("button", { name: "filters" }));
    fireEvent.click(screen.getByText("export"));
    expect(screen.queryByDisplayValue("Old clip")).toBeNull();
  },
);
