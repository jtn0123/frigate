import { render, screen } from "@testing-library/react";
import type { PropsWithChildren } from "react";
import { MemoryRouter } from "react-router-dom";
import { TooltipProvider } from "@/components/ui/tooltip";
import type { CameraConfig, FrigateConfig } from "@/types/frigateConfig";
import { afterEach, expect, it, vi } from "vitest";
import LiveCameraView from "../LiveCameraView";

const state = vi.hoisted(() => ({ loading: true, desktop: true }));
vi.mock("swr", async (original) => ({
  ...(await original<typeof import("swr")>()),
  default: () => ({ isLoading: state.loading }),
}));
vi.mock("react-device-detect", async (original) => ({
  ...(await original<typeof import("react-device-detect")>()),
  get isDesktop() {
    return state.desktop;
  },
  get isMobile() {
    return !state.desktop;
  },
  useMobileOrientation: () => ({ isPortrait: true }),
}));
vi.mock("react-i18next", async (original) => ({
  ...(await original<typeof import("react-i18next")>()),
  useTranslation: () => ({ t: (key: string) => key, i18n: { language: "en" } }),
}));
vi.mock("@/hooks/use-user-persistence", () => ({
  useUserPersistence: (_key: string, value: unknown) => [
    value,
    vi.fn(),
    true,
    vi.fn(),
  ],
}));
vi.mock("@/hooks/use-auto-live-stream", () => ({
  useAutoLiveStream: () => ({}),
}));
vi.mock("@/api/ws", async (original) => {
  const field = () => ({ payload: "OFF", send: vi.fn() });
  return {
    ...(await original<typeof import("@/api/ws")>()),
    useAudioLiveTranscription: field,
    useAudioState: field,
    useAudioTranscriptionState: field,
    useAutotrackingState: field,
    useDetectState: field,
    useEnabledState: field,
    usePtzCommand: field,
    useRecordingsState: field,
    useSnapshotsState: field,
  };
});
vi.mock("@/components/player/LivePlayer", () => ({
  default: ({ className }: { className: string }) => (
    <div data-testid="player" className={className} />
  ),
}));
vi.mock("@/components/overlay/PtzControlPanel", () => ({
  default: () => null,
}));
vi.mock("../../settings/ObjectSettingsView", () => ({ default: () => null }));
vi.mock("react-konva", () => ({
  Stage: () => null,
  Layer: () => null,
  Rect: () => null,
}));
vi.mock("@/components/ui/dropdown-menu", async (original) => ({
  ...(await original<typeof import("@/components/ui/dropdown-menu")>()),
  DropdownMenuContent: ({ children }: PropsWithChildren) => children,
}));
vi.mock("@/components/ui/drawer", async (original) => ({
  ...(await original<typeof import("@/components/ui/drawer")>()),
  DrawerContent: ({ children }: PropsWithChildren) => children,
}));
const asCamera = (value: unknown) => value as CameraConfig;
const asConfig = (value: unknown) => value as FrigateConfig;
const camera = asCamera({
  name: "front",
  live: { streams: { Main: "front" } },
  detect: { width: 1280, height: 720 },
  record: {},
  onvif: { host: "", autotracking: {} },
  audio: {},
  audio_transcription: {},
});
const config = asConfig({
  go2rtc: { streams: { front: [] } },
  cameras: { front: camera },
});

afterEach(() => vi.unstubAllGlobals());

it.each([true, false])(
  "waits for audio metadata before reporting availability (desktop %s)",
  (desktop) => {
    state.desktop = desktop;
    state.loading = true;
    vi.stubGlobal("MediaSource", class {});
    const view = () => (
      <MemoryRouter>
        <TooltipProvider>
          <LiveCameraView
            camera={camera}
            config={config}
            supportsFullscreen={false}
            fullscreen={false}
            toggleFullscreen={vi.fn()}
          />
        </TooltipProvider>
      </MemoryRouter>
    );
    const { rerender } = render(view());
    expect(screen.getByText("stream.metadata.loading")).toBeVisible();
    expect(screen.queryByText("stream.audio.unavailable")).toBeNull();
    expect(
      screen
        .getByTestId("player")
        .parentElement?.style.getPropertyValue("--camera-aspect"),
    ).toBe(String(1280 / 720));
    state.loading = false;
    rerender(view());
    expect(screen.getByText("stream.audio.unavailable")).toBeVisible();
    expect(screen.queryByText("stream.metadata.loading")).toBeNull();
  },
);
