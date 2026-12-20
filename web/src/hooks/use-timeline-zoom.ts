import {
  useState,
  useEffect,
  useLayoutEffect,
  useCallback,
  useRef,
} from "react";
import { TimelineZoomDirection } from "@/types/review";

type ZoomSettings = {
  segmentDuration: number;
  timestampSpread: number;
};

type UseTimelineZoomProps = {
  zoomSettings: ZoomSettings;
  zoomLevels: ZoomSettings[];
  onZoomChange: (newZoomLevel: number) => void;
  pinchThresholdPercent?: number;
  timelineRef: React.RefObject<HTMLDivElement | null>;
  timelineDuration: number;
};

export function useTimelineZoom({
  zoomSettings,
  zoomLevels,
  onZoomChange,
  pinchThresholdPercent = 20,
  timelineRef,
  timelineDuration,
}: UseTimelineZoomProps) {
  const settingsLevel = zoomLevels.findIndex(
    (level) =>
      level.segmentDuration === zoomSettings.segmentDuration &&
      level.timestampSpread === zoomSettings.timestampSpread,
  );
  const [zoomLevel, setZoomLevel] = useState(settingsLevel);
  const levelRef = useRef(settingsLevel);
  const [zoomDirection, setZoomDirection] =
    useState<TimelineZoomDirection>(null);
  const touchStartDistanceRef = useRef(0);
  const pendingCenter = useRef<number | null>(null);
  const animationTimer = useRef<ReturnType<typeof setTimeout> | undefined>(
    undefined,
  );
  const wheelDeltaRef = useRef(0);
  const wheelTimer = useRef<ReturnType<typeof setTimeout> | undefined>(
    undefined,
  );

  const cancelWheel = useCallback(() => {
    clearTimeout(wheelTimer.current);
    wheelTimer.current = undefined;
    wheelDeltaRef.current = 0;
  }, []);

  // The buttons change the settings directly, outside the gesture handler.
  useLayoutEffect(() => {
    if (settingsLevel !== levelRef.current) {
      cancelWheel();
      pendingCenter.current = null;
      levelRef.current = settingsLevel;
      setZoomLevel(settingsLevel);
    }
  }, [settingsLevel, cancelWheel]);

  // Read the ref after commit. A change in scale can replace the rail with
  // a skeleton until the new motion samples arrive, then mount a new node.
  useLayoutEffect(() => {
    const element = timelineRef.current;
    if (element && pendingCenter.current !== null) {
      element.scrollTop = Math.max(
        0,
        pendingCenter.current - element.clientHeight / 2,
      );
      pendingCenter.current = null;
    }
  });

  useEffect(() => {
    return () => clearTimeout(animationTimer.current);
  }, []);

  const handleZoom = useCallback(
    (delta: number) => {
      cancelWheel();
      setZoomDirection(delta > 0 ? "out" : "in");
      clearTimeout(animationTimer.current);
      animationTimer.current = setTimeout(() => setZoomDirection(null), 500);

      const newLevel = Math.max(
        0,
        Math.min(zoomLevels.length - 1, levelRef.current - delta),
      );
      const level = zoomLevels[newLevel];
      if (!level || newLevel === levelRef.current) return;

      levelRef.current = newLevel;
      setZoomLevel(newLevel);
      const element = timelineRef.current;
      if (!element) return;

      const { scrollTop, clientHeight, scrollHeight } = element;
      // Recording and motion search supply the range in reverse time order.
      const duration = Math.abs(timelineDuration);
      if (scrollHeight > 0 && duration > 0 && level.segmentDuration > 0) {
        const centerRatio = (scrollTop + clientHeight / 2) / scrollHeight;
        pendingCenter.current =
          centerRatio * (duration / level.segmentDuration) * 8;
      }
      onZoomChange(newLevel);
    },
    [cancelWheel, zoomLevels, onZoomChange, timelineRef, timelineDuration],
  );

  const handleWheel = useCallback(
    (event: WheelEvent) => {
      if (!event.ctrlKey) return;
      event.preventDefault();
      if (wheelTimer.current !== undefined) return;

      wheelDeltaRef.current += event.deltaY;
      if (Math.abs(wheelDeltaRef.current) >= 200) {
        wheelTimer.current = setTimeout(() => {
          handleZoom(wheelDeltaRef.current > 0 ? 1 : -1);
        }, 200);
      }
    },
    [handleZoom],
  );

  const handleTouchStart = useCallback((event: TouchEvent) => {
    if (event.touches.length === 2) {
      event.preventDefault();
      const touch1 = event.touches[0];
      const touch2 = event.touches[1];
      const distance = Math.hypot(
        touch1.clientX - touch2.clientX,
        touch1.clientY - touch2.clientY,
      );
      touchStartDistanceRef.current = distance;
    }
  }, []);

  const handleTouchMove = useCallback(
    (event: TouchEvent) => {
      if (event.touches.length === 2) {
        event.preventDefault();
        const touch1 = event.touches[0];
        const touch2 = event.touches[1];
        const currentDistance = Math.hypot(
          touch1.clientX - touch2.clientX,
          touch1.clientY - touch2.clientY,
        );

        const distanceDelta = currentDistance - touchStartDistanceRef.current;
        const pinchThreshold =
          (window.innerHeight * pinchThresholdPercent) / 100;

        if (Math.abs(distanceDelta) > pinchThreshold) {
          handleZoom(distanceDelta > 0 ? -1 : 1);
          touchStartDistanceRef.current = currentDistance;
        }
      }
    },
    [handleZoom, pinchThresholdPercent],
  );

  const binding = useRef<{
    element: HTMLDivElement;
    controller: AbortController;
  } | null>(null);
  const detach = useCallback(() => {
    binding.current?.controller.abort();
    binding.current = null;
    cancelWheel();
  }, [cancelWheel]);

  // Clean up the old closures before the next binding, or on unmount.
  useLayoutEffect(
    () => detach,
    [detach, handleWheel, handleTouchMove, handleTouchStart],
  );
  useLayoutEffect(() => {
    const element = timelineRef.current;
    if (element === (binding.current?.element ?? null)) return;
    detach();
    if (!element) return;
    const controller = new AbortController();
    const options = { passive: false, signal: controller.signal };
    element.addEventListener("wheel", handleWheel, options);
    element.addEventListener("touchstart", handleTouchStart, options);
    element.addEventListener("touchmove", handleTouchMove, options);
    binding.current = { element, controller };
  });

  return {
    zoomLevel,
    handleZoom,
    isZooming: zoomDirection !== null,
    zoomDirection,
  };
}
