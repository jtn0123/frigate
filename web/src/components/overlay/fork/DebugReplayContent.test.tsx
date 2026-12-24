import "@testing-library/jest-dom/vitest";
import { fireEvent, render, screen, waitFor } from "@testing-library/react";
import { beforeEach, describe, expect, it, vi } from "vitest";
import { Dialog, DialogContent } from "@/components/ui/dialog";
import { DebugReplayContent } from "../DebugReplayDialog";

const page = vi.hoisted(() => ({
  active: true,
  refresh: vi.fn<() => Promise<void>>(),
  post: vi.fn<(url: string) => Promise<unknown>>(),
  error: vi.fn(),
}));
vi.mock("react-i18next", async (original) => ({
  ...(await original<typeof import("react-i18next")>()),
  useTranslation: () => ({ t: (key: string) => key }),
}));
vi.mock("swr", () => ({
  default: () => ({
    data: { active: page.active, source_camera: "front" },
    mutate: page.refresh,
  }),
}));
vi.mock("axios", () => ({ default: { post: page.post } }));
vi.mock("sonner", () => ({ toast: { error: page.error } }));
vi.mock("@/hooks/use-camera-friendly-name", () => ({
  useCameraFriendlyName: () => "Front",
}));
vi.mock("../CustomTimeSelector", () => ({ CustomTimeSelector: () => null }));

const stop = () => screen.queryByText("dialog.activeSession.stop");
const start = () => screen.getByRole("button", { name: "dialog.startButton" });

function setup() {
  render(
    <Dialog open>
      <DialogContent>
        <DebugReplayContent
          currentTime={100}
          latestTime={200}
          selectedOption="1"
          isStarting={false}
          onSelectedOptionChange={vi.fn()}
          onStart={vi.fn()}
          onCancel={vi.fn()}
          setRange={vi.fn()}
          setMode={vi.fn()}
        />{" "}
      </DialogContent>
    </Dialog>,
  );
}

describe("a debug replay that is already running", () => {
  beforeEach(() => {
    page.active = true;
    page.refresh.mockReset().mockResolvedValue(undefined);
    page.post.mockReset().mockResolvedValue({});
    page.error.mockReset();
  });

  it("can be stopped before another one starts", async () => {
    setup();
    expect(start()).toBeDisabled();
    fireEvent.click(stop()!);

    await waitFor(() => expect(page.refresh).toHaveBeenCalledOnce());
    expect(page.post).toHaveBeenCalledWith("debug_replay/stop");
    expect(page.error).not.toHaveBeenCalled();
  });

  it("stays quiet when the session had already ended", async () => {
    page.post.mockRejectedValue({ response: { status: 400 } });
    setup();
    fireEvent.click(stop()!);

    await waitFor(() => expect(page.refresh).toHaveBeenCalledOnce());
    expect(page.error).not.toHaveBeenCalled();
  });

  it("reports a failed stop and allows another try", async () => {
    page.post.mockRejectedValue(new Error("offline"));
    setup();
    fireEvent.click(stop()!);

    await waitFor(() => expect(page.error).toHaveBeenCalledOnce());
    await waitFor(() => expect(stop()).toBeEnabled());
  });

  it("shows nothing when no session is running", () => {
    page.active = false;
    setup();
    expect(stop()).toBeNull();
    expect(start()).toBeEnabled();
  });
});
