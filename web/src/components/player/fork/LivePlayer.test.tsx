import { fireEvent, render, screen } from "@testing-library/react";
import { afterEach, expect, it, vi } from "vitest";
import type { CameraConfig } from "@/types/frigateConfig";
import LivePlayer from "../LivePlayer";

vi.mock("@/hooks/use-camera-activity", () => ({
  useCameraActivity: () => ({ enabled: true, objects: [] }),
}));
vi.mock("@/hooks/use-camera-friendly-name", () => ({
  useCameraFriendlyName: () => "Camera",
}));
vi.mock("../../camera/AutoUpdatingCameraImage", () => ({
  default: () => null,
}));
vi.mock("react-i18next", async (original) => ({
  ...(await original<typeof import("react-i18next")>()),
  useTranslation: () => ({ t: (key: string) => key }),
}));
vi.mock("../lazyPlayers", () => {
  const Video = ({ onPlaying }: { onPlaying: () => void }) => (
    <video muted data-testid="video" onPlaying={onPlaying} />
  );
  return { WebRtcPlayer: Video, MSEPlayer: Video };
});

const asCamera = (value: unknown) => value as CameraConfig;
const props = {
  cameraConfig: asCamera({
    name: "camera",
    live: { streams: {} },
    detect: { width: 640, height: 360 },
  }),
  streamName: "main",
  showStillWithoutActivity: false,
  useWebGL: false,
  playInBackground: false,
};
afterEach(() => {
  vi.restoreAllMocks();
  vi.unstubAllGlobals();
});

it.each(["stream", "mode"])(
  "covers a %s change with the outgoing picture until playback starts",
  (change) => {
    vi.stubGlobal("MediaSource", class {});
    const drawImage = vi.fn();
    const asContext = (value: unknown) => value as CanvasRenderingContext2D;
    vi.spyOn(HTMLCanvasElement.prototype, "getContext").mockReturnValue(
      asContext({ drawImage }),
    );
    const { container, rerender } = render(
      <LivePlayer {...props} preferredLiveMode="mse" />,
    );
    const video = screen.getByTestId("video");
    Object.defineProperties(video, {
      readyState: { value: 2 },
      videoWidth: { value: 640 },
      videoHeight: { value: 360 },
    });
    fireEvent.playing(video);
    rerender(
      <LivePlayer
        {...props}
        preferredLiveMode={change === "mode" ? "webrtc" : "mse"}
        streamName={change === "stream" ? "sub" : "main"}
      />,
    );
    expect(drawImage).toHaveBeenCalledWith(video, 0, 0);
    expect(container.querySelector("canvas")).toHaveAttribute("width", "640");
    expect(screen.queryByRole("status")).toBeNull();
    fireEvent.playing(screen.getByTestId("video"));
    expect(container.querySelector("canvas")).toBeNull();
  },
);
