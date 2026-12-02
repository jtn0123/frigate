import { act, cleanup, render } from "@testing-library/react";
import { AxiosError, AxiosHeaders, type AxiosResponse } from "axios";
import { afterAll, afterEach, beforeEach, expect, it, vi } from "vitest";
import type { ReactNode } from "react";
import HlsVideoPlayer from "../HlsVideoPlayer";

// B57 (upstream #25075): a frame upload to Frigate+ that fails reports an
// error, and a rate-limited one says how long to wait

vi.hoisted(() =>
  vi.stubGlobal("MediaError", {
    MEDIA_ERR_ABORTED: 1,
    MEDIA_ERR_NETWORK: 2,
    MEDIA_ERR_DECODE: 3,
    MEDIA_ERR_SRC_NOT_SUPPORTED: 4,
  }),
);
afterAll(() => vi.unstubAllGlobals());

const state = vi.hoisted(() => ({
  onUploadFrame: undefined as (() => void) | undefined,
  success: vi.fn(),
  error: vi.fn(),
}));

vi.mock("hls.js", () => ({
  default: class {
    static isSupported = () => true;
    static Events = { ERROR: "error", FRAG_LOADED: "loaded" };
    static ErrorTypes = {};
    static ErrorDetails = {};
    bandwidthEstimate = 0;
    levels = [];
    on = vi.fn();
    attachMedia = vi.fn();
    loadSource = vi.fn();
    destroy = vi.fn();
  },
}));
vi.mock("swr", () => ({ default: () => ({ data: {} }) }));
vi.mock("react-i18next", () => ({
  useTranslation: () => ({ i18n: { language: "en" }, t: (key: string) => key }),
}));
vi.mock("sonner", () => ({
  toast: { error: state.error, success: state.success },
}));
vi.mock("react-zoom-pan-pinch", () => ({
  TransformWrapper: ({ children }: { children: ReactNode }) => children,
  TransformComponent: ({ children }: { children: ReactNode }) => children,
}));
vi.mock("../VideoControls", () => ({
  default: (props: { onUploadFrame?: () => void }) => {
    state.onUploadFrame = props.onUploadFrame;
    return null;
  },
}));
vi.mock("@/components/overlay/ObjectTrackOverlay", () => ({
  default: () => null,
}));
vi.mock("@/hooks/use-is-admin", () => ({ useIsAdmin: () => true }));
vi.mock("@/hooks/use-overlay-state", () => ({
  useOverlayState: (_key: string, fallback: unknown) => [fallback, vi.fn()],
}));
vi.mock("@/hooks/use-user-persistence", () => ({
  useUserPersistence: (_key: string, fallback: unknown) => [fallback, vi.fn()],
}));
vi.mock("@/hooks/fork/use-phone-detail-controls", () => ({
  usePhoneDetailControls: () => undefined,
}));

type Upload = (playTime: number) => Promise<AxiosResponse> | undefined;

function mount(upload: Upload, currentTime: number) {
  const videoRef = { current: null as HTMLVideoElement | null };
  render(
    <HlsVideoPlayer
      videoRef={videoRef}
      visible
      currentSource={{ playlist: "test.m3u8", startPosition: 0 }}
      hotKeys={false}
      supportsFullscreen={false}
      fullscreen={false}
      onUploadFrame={upload}
    />,
  );
  Object.defineProperty(videoRef.current, "currentTime", {
    configurable: true,
    value: currentTime,
  });
  act(() => state.onUploadFrame?.());
}

function response(status: number) {
  const config = { headers: new AxiosHeaders() };
  return { status, statusText: "", headers: {}, config, data: null };
}

beforeEach(() => {
  state.onUploadFrame = undefined;
  vi.spyOn(HTMLMediaElement.prototype, "load").mockImplementation(
    () => undefined,
  );
  vi.spyOn(HTMLMediaElement.prototype, "pause").mockImplementation(
    () => undefined,
  );
});
afterEach(() => {
  cleanup();
  vi.clearAllMocks();
  vi.restoreAllMocks();
});

it("confirms an accepted frame upload", async () => {
  const upload = vi.fn<Upload>(() => Promise.resolve(response(200)));
  mount(upload, 12);

  await vi.waitFor(() =>
    expect(state.success).toHaveBeenCalledWith(
      "toast.success.submittedFrigatePlus",
      { position: "top-center" },
    ),
  );
  expect(upload).toHaveBeenCalledWith(12);
  expect(state.error).not.toHaveBeenCalled();
});

it("reports a rejected frame upload as an error", async () => {
  mount(() => Promise.resolve(response(500)), 12);

  await vi.waitFor(() =>
    expect(state.error).toHaveBeenCalledWith(
      "toast.error.submitFrigatePlusFailed",
      { position: "top-center" },
    ),
  );
  expect(state.success).not.toHaveBeenCalled();
});

it("says to retry later when Frigate+ rate limits the upload", async () => {
  const config = { headers: new AxiosHeaders() };
  const limited = new AxiosError("limited", "ERR_BAD_REQUEST", config, null, {
    ...response(429),
    data: {},
  });
  mount(() => Promise.reject(limited), 12);

  await vi.waitFor(() =>
    expect(state.error).toHaveBeenCalledWith("plusRateLimited.retryLater", {
      position: "top-center",
    }),
  );
});

it("does not upload before the video has a position", async () => {
  const upload = vi.fn<Upload>();
  mount(upload, 0);

  await Promise.resolve();
  expect(upload).not.toHaveBeenCalled();
  expect(state.success).not.toHaveBeenCalled();
  expect(state.error).not.toHaveBeenCalled();
});
