import { isMobile } from "react-device-detect";
import { timelineKeyValue } from "@/utils/timelineKeys";
import { useTranslation } from "react-i18next";
import React, {
  useId,
  useRef,
  useState,
  useMemo,
  useCallback,
  useEffect,
} from "react";
import { SummarySegment } from "./SummarySegment";
import {
  ConsolidatedSegmentData,
  MotionData,
  ReviewSegment,
  ReviewSeverity,
} from "@/types/review";
import { useTimelineUtils } from "@/hooks/use-timeline-utils";
import MotionSummaryStrip from "./fork/MotionSummaryStrip";

const NO_EVENTS: ReviewSegment[] = [];

export type SummaryTimelineProps = {
  reviewTimelineRef: React.RefObject<HTMLDivElement | null>;
  timelineStart: number;
  timelineEnd: number;
  segmentDuration: number;
  events?: ReviewSegment[];
  severityType?: ReviewSeverity;
  motionData?: MotionData[];
  motionScale?: number;
};

export function SummaryTimeline({
  reviewTimelineRef,
  timelineStart,
  timelineEnd,
  segmentDuration,
  events = NO_EVENTS,
  severityType,
  motionData,
  motionScale,
}: Readonly<SummaryTimelineProps>) {
  const { t } = useTranslation("fork");
  const generatedTimelineId = useId();
  const [controlledTimelineId, setControlledTimelineId] =
    useState(generatedTimelineId);
  const [scrollPercent, setScrollPercent] = useState(0);
  const summaryTimelineRef = useRef<HTMLDivElement>(null);
  const visibleSectionRef = useRef<HTMLDivElement>(null);

  const [isDragging, setIsDragging] = useState(false);
  const [scrollStartPosition, setScrollStartPosition] = useState<number>(0);
  const [initialReviewTimelineScrollTop, setInitialReviewTimelineScrollTop] =
    useState<number>(0);

  const observer = useRef<ResizeObserver | null>(null);

  const reviewTimelineDuration = useMemo(
    () => timelineStart - timelineEnd + 4 * segmentDuration,
    [timelineEnd, timelineStart, segmentDuration],
  );

  const { alignStartDateToTimeline, alignEndDateToTimeline } = useTimelineUtils(
    {
      segmentDuration,
      timelineDuration: reviewTimelineDuration,
      timelineRef: reviewTimelineRef,
    },
  );

  const consolidatedSegments = useMemo(() => {
    const filteredEvents = events.filter(
      (event) => event.severity === severityType,
    );

    filteredEvents.sort((a, b) => a.start_time - b.start_time);

    const consolidated: ConsolidatedSegmentData[] = [];

    let currentTime = alignEndDateToTimeline(timelineEnd);
    const timelineStartAligned = alignStartDateToTimeline(timelineStart);

    filteredEvents.forEach((event) => {
      const alignedStartTime = Math.max(
        alignStartDateToTimeline(event.start_time),
        currentTime,
      );
      const alignedEndTime = Math.min(
        event.end_time
          ? alignEndDateToTimeline(event.end_time)
          : alignedStartTime + segmentDuration,
        timelineStartAligned,
      );

      if (alignedStartTime < alignedEndTime) {
        if (alignedStartTime > currentTime) {
          consolidated.push({
            startTime: currentTime,
            endTime: alignedStartTime,
            severity: "empty",
            reviewed: false,
          });
        }

        consolidated.push({
          startTime: alignedStartTime,
          endTime: alignedEndTime,
          severity: event.severity,
          reviewed: event.has_been_reviewed,
        });

        currentTime = alignedEndTime;
      }
    });

    if (currentTime < timelineStartAligned) {
      consolidated.push({
        startTime: currentTime,
        endTime: timelineStartAligned,
        severity: "empty",
        reviewed: false,
      });
    }

    return consolidated.length > 0
      ? consolidated
      : [
          {
            startTime: alignEndDateToTimeline(timelineEnd),
            endTime: timelineStartAligned,
            severity: "empty" as const,
            reviewed: false,
          },
        ];
  }, [
    events,
    severityType,
    timelineStart,
    timelineEnd,
    alignStartDateToTimeline,
    alignEndDateToTimeline,
    segmentDuration,
  ]);

  useEffect(() => {
    const content = reviewTimelineRef.current;
    if (!content) return;
    const assigned = !content.id;
    if (assigned) content.id = generatedTimelineId;
    setControlledTimelineId(content.id);
    return () => {
      if (assigned && content.id === generatedTimelineId)
        content.removeAttribute("id");
    };
  }, [reviewTimelineRef, generatedTimelineId]);

  const setVisibleSectionStyles = useCallback(() => {
    if (
      reviewTimelineRef.current &&
      summaryTimelineRef.current &&
      visibleSectionRef.current
    ) {
      const content = reviewTimelineRef.current;
      const summary = summaryTimelineRef.current;
      const {
        clientHeight: reviewTimelineVisibleHeight,
        scrollHeight: reviewTimelineFullHeight,
        scrollTop: scrolled,
      } = content;
      const { clientHeight: summaryTimelineVisibleHeight } = summary;

      const maxScroll = reviewTimelineFullHeight - reviewTimelineVisibleHeight;
      setScrollPercent(
        maxScroll > 0 ? Math.round((scrolled / maxScroll) * 100) : 0,
      );
      const fraction =
        reviewTimelineFullHeight > 0
          ? reviewTimelineVisibleHeight / reviewTimelineFullHeight
          : 1;
      const height = Math.min(
        summaryTimelineVisibleHeight,
        Math.max(isMobile ? 20 : 12, summaryTimelineVisibleHeight * fraction),
      );
      const travel = summaryTimelineVisibleHeight - height;
      visibleSectionRef.current.style.height = `${height}px`;
      visibleSectionRef.current.style.top = `${maxScroll > 0 ? (travel * scrolled) / maxScroll : 0}px`;
    }
  }, [reviewTimelineRef, summaryTimelineRef, visibleSectionRef]);

  useEffect(() => {
    if (reviewTimelineRef.current && summaryTimelineRef.current) {
      const content = reviewTimelineRef.current;

      const handleScroll = () => {
        setVisibleSectionStyles();
      };

      // Set initial styles
      setVisibleSectionStyles();

      observer.current = new ResizeObserver(() => {
        setVisibleSectionStyles();
      });
      observer.current.observe(content);

      content.addEventListener("scroll", handleScroll);

      return () => {
        content.removeEventListener("scroll", handleScroll);
      };
    }
  }, [
    reviewTimelineRef,
    summaryTimelineRef,
    setVisibleSectionStyles,
    reviewTimelineDuration,
    segmentDuration,
  ]);

  const timelineClick = useCallback(
    (
      e: React.MouseEvent<HTMLDivElement> | React.TouchEvent<HTMLDivElement>,
    ) => {
      if (visibleSectionRef.current?.contains(e.target as Node)) return;
      // prevent default only for mouse events
      // to avoid chrome/android issues
      if (e.nativeEvent instanceof MouseEvent) {
        e.preventDefault();
      }
      e.stopPropagation();

      let clientY;
      if ("TouchEvent" in window && e.nativeEvent instanceof TouchEvent) {
        clientY = e.nativeEvent.changedTouches.item(0)?.clientY;
      } else if (e.nativeEvent instanceof MouseEvent) {
        clientY = e.nativeEvent.clientY;
      }
      if (
        clientY !== undefined &&
        reviewTimelineRef.current &&
        summaryTimelineRef.current &&
        visibleSectionRef.current
      ) {
        const { clientHeight: summaryTimelineVisibleHeight } =
          summaryTimelineRef.current;

        const rect = summaryTimelineRef.current.getBoundingClientRect();
        const summaryTimelineTop = rect.top;

        const { scrollHeight: reviewTimelineHeight } =
          reviewTimelineRef.current;

        const { clientHeight: visibleSectionHeight } =
          visibleSectionRef.current;

        const travel = summaryTimelineVisibleHeight - visibleSectionHeight;
        if (travel <= 0) return;
        const fraction = Math.max(
          0,
          Math.min(
            1,
            (clientY - summaryTimelineTop - visibleSectionHeight / 2) / travel,
          ),
        );
        reviewTimelineRef.current.scrollTo({
          top: Math.round(
            (reviewTimelineHeight - reviewTimelineRef.current.clientHeight) *
              fraction,
          ),
          behavior: "smooth",
        });
      }
    },
    [reviewTimelineRef, summaryTimelineRef, visibleSectionRef],
  );

  const handleMouseDown = useCallback(
    (
      e: React.MouseEvent<HTMLDivElement> | React.TouchEvent<HTMLDivElement>,
    ) => {
      // prevent default only for mouse events
      // to avoid chrome/android issues
      if (e.nativeEvent instanceof MouseEvent) {
        e.preventDefault();
      }
      e.stopPropagation();
      setIsDragging(true);

      let clientY;
      if ("TouchEvent" in window && e.nativeEvent instanceof TouchEvent) {
        clientY = e.nativeEvent.touches[0].clientY;
      } else if (e.nativeEvent instanceof MouseEvent) {
        clientY = e.nativeEvent.clientY;
      }
      if (
        clientY !== undefined &&
        summaryTimelineRef.current &&
        reviewTimelineRef.current
      ) {
        setScrollStartPosition(clientY);
        setInitialReviewTimelineScrollTop(reviewTimelineRef.current.scrollTop);
      }
    },
    [setIsDragging, summaryTimelineRef, reviewTimelineRef],
  );

  const handleMouseUp = useCallback(
    (e: MouseEvent | TouchEvent) => {
      e.preventDefault();
      e.stopPropagation();
      if (isDragging) {
        setIsDragging(false);
      }
    },
    [isDragging, setIsDragging],
  );

  const handleMouseMove = useCallback(
    (e: MouseEvent | TouchEvent) => {
      if (
        summaryTimelineRef.current &&
        reviewTimelineRef.current &&
        visibleSectionRef.current
      ) {
        // prevent default only for mouse events
        // to avoid chrome/android issues
        if (e instanceof MouseEvent) {
          e.preventDefault();
        }
        e.stopPropagation();
        let clientY;
        if ("TouchEvent" in window && e instanceof TouchEvent) {
          clientY = e.touches[0].clientY;
        } else if (e instanceof MouseEvent) {
          clientY = e.clientY;
        }
        if (isDragging && clientY !== undefined) {
          const { clientHeight: summaryTimelineVisibleHeight } =
            summaryTimelineRef.current;

          const {
            scrollHeight: reviewTimelineHeight,
            clientHeight: reviewTimelineVisibleHeight,
          } = reviewTimelineRef.current;

          const { clientHeight: visibleSectionHeight } =
            visibleSectionRef.current;

          const travel = summaryTimelineVisibleHeight - visibleSectionHeight;
          if (travel <= 0) return;
          const maxScroll = reviewTimelineHeight - reviewTimelineVisibleHeight;
          const deltaY = ((clientY - scrollStartPosition) * maxScroll) / travel;
          const newScrollTop = Math.max(
            0,
            Math.min(initialReviewTimelineScrollTop + deltaY, maxScroll),
          );

          reviewTimelineRef.current.scrollTop = newScrollTop;
        }
      }
    },
    [
      initialReviewTimelineScrollTop,
      isDragging,
      reviewTimelineRef,
      scrollStartPosition,
    ],
  );

  const documentRef = useRef<Document | null>(document);
  useEffect(() => {
    const documentInstance = documentRef.current;

    if (isDragging) {
      documentInstance?.addEventListener("mousemove", handleMouseMove);
      documentInstance?.addEventListener("touchmove", handleMouseMove);
      documentInstance?.addEventListener("mouseup", handleMouseUp);
      documentInstance?.addEventListener("touchend", handleMouseUp);
    } else {
      documentInstance?.removeEventListener("mousemove", handleMouseMove);
      documentInstance?.removeEventListener("touchmove", handleMouseMove);
      documentInstance?.removeEventListener("mouseup", handleMouseUp);
      documentInstance?.removeEventListener("touchend", handleMouseUp);
    }
    return () => {
      documentInstance?.removeEventListener("mousemove", handleMouseMove);
      documentInstance?.removeEventListener("touchmove", handleMouseMove);
      documentInstance?.removeEventListener("mouseup", handleMouseUp);
      documentInstance?.removeEventListener("touchend", handleMouseUp);
    };
  }, [handleMouseMove, handleMouseUp, isDragging]);

  const handleScrollKey = (event: React.KeyboardEvent<HTMLDivElement>) => {
    const content = reviewTimelineRef.current;
    if (!content || event.target !== event.currentTarget) return;
    // Scrolling down moves toward the older footage displayed at the bottom.
    const scrollKeys: Record<string, string> = {
      ArrowDown: "ArrowRight",
      ArrowUp: "ArrowLeft",
      PageDown: "PageUp",
      PageUp: "PageDown",
    };
    const key = scrollKeys[event.key] ?? event.key;
    const next = timelineKeyValue(
      key,
      content.scrollTop,
      0,
      Math.max(0, content.scrollHeight - content.clientHeight),
      40,
    );
    if (next === undefined) return;
    event.preventDefault();
    content.scrollTo({ top: next });
  };

  return (
    <div
      className={`no-scrollbar relative h-full select-none overflow-hidden border-l-[1px] border-neutral-700 bg-secondary`}
      role="scrollbar"
      aria-controls={controlledTimelineId}
      aria-label={t("timelineAccessibility.overview")}
      aria-orientation="vertical"
      aria-valuemin={0}
      aria-valuemax={100}
      aria-valuenow={scrollPercent}
      tabIndex={0}
      onKeyDown={handleScrollKey}
      onClick={timelineClick}
      onTouchEnd={timelineClick}
      onMouseDown={(event) => {
        if (visibleSectionRef.current?.contains(event.target as Node))
          handleMouseDown(event);
      }}
      onTouchStart={(event) => {
        if (visibleSectionRef.current?.contains(event.target as Node))
          handleMouseDown(event);
      }}
    >
      {motionData && motionScale && (
        <MotionSummaryStrip
          timelineStart={timelineStart}
          timelineEnd={timelineEnd}
          motionData={motionData}
          motionScale={motionScale}
        />
      )}
      <div
        ref={summaryTimelineRef}
        className="relative z-10 flex h-full flex-col-reverse"
      >
        {consolidatedSegments.map((segment, index) => (
          <SummarySegment
            key={`${segment.startTime}-${segment.endTime}+${index}`}
            segmentData={segment}
            totalDuration={timelineStart - timelineEnd}
          />
        ))}
      </div>
      <div
        ref={visibleSectionRef}
        className={`absolute z-20 w-full touch-none border-y border-primary/60 bg-primary/30 ${
          isDragging ? "cursor-grabbing" : "cursor-grab"
        }`}
      ></div>
    </div>
  );
}

export default SummaryTimeline;
