import { render, screen } from "@testing-library/react";
import { expect, it, vi } from "vitest";
import type { Event } from "@/types/event";
import { TrackingDetails } from "../TrackingDetails";

const mock = vi.hoisted(() => ({
  offset: 1500,
  manifests: new Set<string>(),
  select: vi.fn(),
}));

vi.mock("@/context/detail-stream-context", () => ({
  useDetailStream: () => ({
    annotationOffset: mock.offset,
    setSelectedObjectIds: mock.select,
  }),
}));

vi.mock("react-i18next", async (original) => ({
  ...(await original<typeof import("react-i18next")>()),
  useTranslation: () => ({ t: (key: string) => key }),
}));

vi.mock("@/hooks/resize-observer", () => ({
  useResizeObserver: () => [{ width: 640, height: 480 }],
}));

vi.mock("swr", () => ({
  default: (key: unknown) => {
    if (typeof key === "string" && key.startsWith("vod/clip/")) {
      mock.manifests.add(key);
    }
    if (key === "config") {
      return {
        data: {
          cameras: {
            front: {
              detect: { width: 640, height: 480 },
              onvif: { autotracking: {} },
            },
          },
          ui: { timezone: "UTC" },
        },
      };
    }
    return {};
  },
}));

vi.mock("@/components/player/HlsVideoPlayer", () => ({
  default: ({ currentSource }: { currentSource: { playlist: string } }) => (
    <output data-testid="clip">{currentSource.playlist}</output>
  ),
}));

it("keeps the manifest and playing clip on the opening offset while seeking", () => {
  const event: Event = {
    id: "event",
    label: "person",
    camera: "front",
    start_time: 100,
    end_time: 125,
    false_positive: false,
    zones: [],
    thumbnail: "",
    has_clip: true,
    has_snapshot: false,
    data: {
      type: "object",
      area: 1,
      ratio: 1,
      score: 1,
      top_score: 1,
      region: [],
      box: [],
      path_data: [],
    },
  };
  const { rerender } = render(
    <TrackingDetails event={event} isAnnotationSettingsOpen />,
  );
  const manifest = "vod/clip/front/start/97.5/end/130.5";
  expect(screen.getByTestId("clip").textContent).toContain(
    manifest + "/index.m3u8",
  );

  mock.offset = 3500;
  rerender(<TrackingDetails event={event} isAnnotationSettingsOpen />);
  expect([...mock.manifests]).toEqual([manifest]);
  expect(screen.getByTestId("clip").textContent).toContain(
    manifest + "/index.m3u8",
  );
});
