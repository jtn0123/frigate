import { lastHours } from "@/lib/fork/recording-range";
import ActivityIndicator from "@/components/indicators/activity-indicator";
import { getStringifiedArgs } from "@/hooks/use-api-filter";
import { useAllowedCameras } from "@/hooks/use-allowed-cameras";
import { useCameraPreviews } from "@/hooks/use-camera-previews";
import { useTimezone } from "@/hooks/use-date-utils";
import { useOverlayState, useSearchEffect } from "@/hooks/use-overlay-state";
import { useUserPersistence } from "@/hooks/use-user-persistence";
import { RecordingStartingPoint } from "@/types/record";
import { wrapAsync } from "@/utils/promise";
import {
  RecordingsSummary,
  ReviewFilter,
  ReviewSegment,
  ReviewSeverity,
  ReviewSummary,
  SegmentedReviewData,
} from "@/types/review";
import { TimelineType } from "@/types/timeline";
import {
  getBeginningOfDayTimestamp,
  getEndOfDayTimestamp,
} from "@/utils/dateUtil";
import {
  parseRecordingReviewLink,
  RECORDING_REVIEW_LINK_PARAM,
} from "@/utils/recordingReviewUrl";
import EventView from "@/views/events/EventView";
import MotionSearchView from "@/views/motion-search/MotionSearchView";
import { RecordingView } from "@/views/recording/RecordingView";
import { useFrigateReviews } from "@/api/ws";
import { swrKey, useApi } from "@/api/fork/client";
import axios from "axios";
import {
  changedReviewIds,
  markReviewedWithUndo,
  markSavedReviews,
} from "@/lib/fork/bulk-actions";
import { reviewPlaybackStart, reviewedSummary } from "@/lib/fork/review-grid";
import { useCallback, useEffect, useMemo, useRef, useState } from "react";
import { useTranslation } from "react-i18next";
import { toast } from "sonner";
import useSWR from "swr";
import ErrorState from "@/components/fork/ErrorState";

export default function Events() {
  const { t } = useTranslation(["views/events"]);

  const { data: config } = useApi("/config", {
    revalidateOnFocus: false,
  });
  const timezone = useTimezone(config);
  const allowedCameras = useAllowedCameras();

  // recordings viewer

  const [severity, setSeverity] = useOverlayState<ReviewSeverity>(
    "severity",
    "alert",
  );

  const [showReviewed, setShowReviewed] = useUserPersistence(
    "showReviewed",
    false,
  );

  const [recording, setRecording] = useOverlayState<
    RecordingStartingPoint | undefined
  >("recording", undefined, false);
  const [motionPreviewsCamera, setMotionPreviewsCamera] = useOverlayState<
    string | undefined
  >("motionPreviewsCamera", undefined);

  const [motionSearchCamera, setMotionSearchCamera] = useState<string | null>(
    null,
  );
  const [motionSearchDay, setMotionSearchDay] = useState<Date | undefined>(
    undefined,
  );

  const reviewCameras = useMemo(() => {
    if (!config?.cameras) {
      return [] as string[];
    }

    return Object.values(config.cameras)
      .filter(
        (conf) =>
          allowedCameras.includes(conf.name) && conf.ui?.review !== false,
      )
      .sort((aConf, bConf) => aConf.ui.order - bConf.ui.order)
      .map((conf) => conf.name);
  }, [allowedCameras, config?.cameras]);

  const selectedMotionSearchCamera = useMemo(() => {
    if (!motionSearchCamera) {
      return null;
    }

    if (reviewCameras.includes(motionSearchCamera)) {
      return motionSearchCamera;
    }

    return reviewCameras[0] ?? null;
  }, [motionSearchCamera, reviewCameras]);

  const motionSearchTimeRange = useMemo(() => {
    if (motionSearchDay) {
      return {
        after: getBeginningOfDayTimestamp(new Date(motionSearchDay)),
        before: getEndOfDayTimestamp(new Date(motionSearchDay)),
      };
    }

    const now = Date.now() / 1000;
    return {
      after: now - 86400,
      before: now,
    };
  }, [motionSearchDay]);

  const closeMotionSearch = useCallback(() => {
    setMotionSearchCamera(null);
    setMotionSearchDay(undefined);
    setBeforeTs(Date.now() / 1000);
  }, []);

  const handleMotionSearchCameraSelect = useCallback((camera: string) => {
    setMotionSearchCamera(camera);
  }, []);

  const handleMotionSearchDaySelect = useCallback((day: Date | undefined) => {
    if (day == undefined) {
      setMotionSearchDay(undefined);
      return;
    }

    const normalizedDay = new Date(day);
    normalizedDay.setHours(0, 0, 0, 0);
    setMotionSearchDay(normalizedDay);
  }, []);

  // Search callbacks run together before React can commit state updates.
  const notificationTab = useRef<TimelineType | undefined>(undefined);
  const requestedReview = useRef(0);
  const mounted = useRef(true);
  useEffect(() => {
    mounted.current = true;
    return () => {
      mounted.current = false;
    };
  }, []);

  const getReviewDayBounds = useCallback((date: Date) => {
    const now = Date.now() / 1000;
    return {
      after: getBeginningOfDayTimestamp(date),
      before: Math.min(getEndOfDayTimestamp(date), now),
    };
  }, []);

  useSearchEffect("tab", (tab: string) => {
    if (tab === "timeline" || tab === "events" || tab === "detail") {
      notificationTab.current = tab;
    }
    return true;
  });

  useSearchEffect("id", (reviewId: string) => {
    const request = ++requestedReview.current;
    const timelineType = notificationTab.current;
    notificationTab.current = undefined;
    axios
      .get(`review/${reviewId}`)
      .then((resp) => {
        if (!mounted.current || request !== requestedReview.current) return;
        if (resp.status == 200 && resp.data) {
          const start = Number(resp.data.start_time);
          const bounds = getReviewDayBounds(new Date(start * 1000));
          const startTime = reviewPlaybackStart(start, bounds.after);

          // One history write: a separate setReviewFilter is overwritten by
          // this one, which still spreads the state from before it (UI67).
          setRecording(
            {
              camera: resp.data.camera,
              startTime,
              severity: resp.data.severity,
              timelineType,
            },
            true,
            { reviewFilter: bounds, ...(timelineType && { timelineType }) },
          );
        }
      })
      .catch(() => {
        if (mounted.current && request === requestedReview.current) {
          toast.error(t("errorState.title", { ns: "fork" }), {
            position: "top-center",
          });
        }
      });

    return true;
  });

  const [startTime, setStartTime] = useState<number>();

  useEffect(() => {
    if (recording) {
      document.title = t("recordings.documentTitle");
    } else {
      document.title = t("documentTitle");
    }
  }, [recording, severity, t]);

  // review filter

  const [reviewFilter, setHistoryFilter] =
    useOverlayState<ReviewFilter>("reviewFilter");
  const setReviewFilter = useCallback(
    (filter: ReviewFilter) => setHistoryFilter(filter, true),
    [setHistoryFilter],
  );
  const reviewSearchParams = useMemo(
    () => getStringifiedArgs(reviewFilter ?? {}),
    [reviewFilter],
  );

  useSearchEffect("cameras", (cameras: string) => {
    setReviewFilter({
      ...reviewFilter,
      cameras: cameras.includes(",") ? cameras.split(",") : [cameras],
    });
    return true;
  });

  const reviewCamerasParam = useMemo(() => {
    const selected: string | undefined = reviewSearchParams["cameras"];

    if (!selected) {
      return reviewCameras.join(",");
    }

    const selectedCameras = new Set(selected.split(","));
    return reviewCameras
      .filter((camera) => selectedCameras.has(camera))
      .join(",");
  }, [reviewCameras, reviewSearchParams]);

  useSearchEffect("labels", (labels: string) => {
    setReviewFilter({
      ...reviewFilter,
      labels: labels.includes(",") ? labels.split(",") : [labels],
    });
    return true;
  });

  useSearchEffect("zones", (zones: string) => {
    setReviewFilter({
      ...reviewFilter,
      zones: zones.includes(",") ? zones.split(",") : [zones],
    });
    return true;
  });

  useSearchEffect("group", (reviewGroup) => {
    if (config && reviewGroup && reviewGroup != "default") {
      // fork (UI93): a saved link can name a group that no longer exists
      if (!Object.hasOwn(config.camera_groups, reviewGroup)) {
        return true;
      }
      const group = config.camera_groups[reviewGroup];
      const isBirdseyeOnly =
        group.cameras.length == 1 && group.cameras[0] == "birdseye";

      if (group && !isBirdseyeOnly) {
        setReviewFilter({
          ...reviewFilter,
          cameras: group.cameras,
        });
      }

      return true;
    }

    return false;
  });

  const onUpdateFilter = useCallback(
    (newFilter: ReviewFilter) => {
      // Write the filter and recording cursor in the same history update.
      if (recording != undefined && newFilter.after != undefined) {
        setRecording({ ...recording, startTime: newFilter.after }, true, {
          reviewFilter: newFilter,
        });
      } else {
        setReviewFilter(newFilter);
      }
    },
    [recording, setRecording, setReviewFilter],
  );

  useSearchEffect(RECORDING_REVIEW_LINK_PARAM, (reviewLinkValue: string) => {
    if (!config) {
      return false;
    }

    const reviewLink = parseRecordingReviewLink(reviewLinkValue);

    if (!reviewLink) {
      toast.error(t("recordings.invalidSharedLink"), {
        position: "top-center",
      });
      return true;
    }

    const validCamera =
      config.cameras[reviewLink.camera] &&
      allowedCameras.includes(reviewLink.camera);

    if (!validCamera) {
      toast.error(t("recordings.invalidSharedCamera"), {
        position: "top-center",
      });
      return true;
    }

    requestedReview.current++;
    const timelineType = notificationTab.current;
    notificationTab.current = undefined;
    setRecording(
      {
        camera: reviewLink.camera,
        startTime: reviewLink.timestamp,
        // severity not actually applicable here, but the type requires it
        // this pattern is also used LiveCameraView to enter recording view
        severity: "alert",
        timelineType,
        navigationSource: "shared-link",
      },
      true,
      {
        ...(timelineType && { timelineType }),
        reviewFilter: {
          ...reviewFilter,
          ...getReviewDayBounds(new Date(reviewLink.timestamp * 1000)),
        },
      },
    );

    return true;
  });

  // review paging

  const [beforeTs, setBeforeTs] = useState(Math.ceil(Date.now() / 1000));
  const last24Hours = useMemo(() => {
    return lastHours(beforeTs, 24);
  }, [beforeTs]);
  const selectedTimeRange = useMemo(() => {
    if (reviewSearchParams["after"] == undefined) {
      return last24Hours;
    }

    return {
      before: Math.ceil(Number(reviewSearchParams["before"])),
      after: Math.floor(Number(reviewSearchParams["after"])),
    };
  }, [last24Hours, reviewSearchParams]);

  // we want to update the items whenever the severity changes
  useEffect(() => {
    if (recording) {
      return;
    }

    const now = Date.now() / 1000;

    if (now - beforeTs > 60) {
      setBeforeTs(now);
    }

    // only refresh when severity changes
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [severity]);

  const reviewSegmentFetcher = useCallback((key: Array<string> | string) => {
    const [path, params] = Array.isArray(key) ? key : [key, undefined];
    return axios.get(path, { params }).then((res) => res.data);
  }, []);

  const getKey = useCallback(() => {
    if (!timezone) {
      return null;
    }

    const params = {
      cameras: reviewCamerasParam,
      labels: reviewSearchParams["labels"],
      zones: reviewSearchParams["zones"],
      reviewed: null, // We want both reviewed and unreviewed items as we filter in the UI
      before: reviewSearchParams["before"] || last24Hours.before,
      after: reviewSearchParams["after"] || last24Hours.after,
    };
    return swrKey("/review", params);
  }, [reviewSearchParams, reviewCamerasParam, last24Hours, timezone]);

  const {
    data: reviews,
    mutate: updateSegments,
    error: reviewsError,
  } = useSWR<ReviewSegment[]>(getKey, reviewSegmentFetcher, {
    revalidateOnFocus: false,
    revalidateOnReconnect: false,
  });

  const reviewItems = useMemo<SegmentedReviewData>(() => {
    if (!reviews) {
      return undefined;
    }

    const all: ReviewSegment[] = [];
    const alerts: ReviewSegment[] = [];
    const detections: ReviewSegment[] = [];
    const motion: ReviewSegment[] = [];

    reviews?.forEach((segment) => {
      all.push(segment);

      switch (segment.severity) {
        case "alert":
          alerts.push(segment);
          break;
        case "detection":
          detections.push(segment);
          break;
        default:
          motion.push(segment);
          break;
      }
    });

    return {
      all: all,
      alert: alerts,
      detection: detections,
      significant_motion: motion,
    };
  }, [reviews]);

  // update review items in place when a review segment ends
  const reviewUpdate = useFrigateReviews();
  useEffect(() => {
    if (
      reviewUpdate?.type !== "end" ||
      !reviews?.some((row) => row.id === reviewUpdate.after.id)
    )
      return;
    const ended = reviewUpdate.after;
    // The broadcast is shared by all users. Only the API knows who watched it.
    void updateSegments(
      (data) =>
        data?.map((row) =>
          row.id === ended.id
            ? { ...ended, has_been_reviewed: row.has_been_reviewed }
            : row,
        ),
      { revalidate: false, populateCache: true },
    );
    // Only consume each broadcast once. A later API result supersedes it.
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [reviewUpdate, updateSegments]);

  // Keep previewed cards in place until the grid changes or is refreshed.
  // A refetch with the same row count must still replace stale cards.
  const [previewed, setPreviewed] = useState<ReadonlySet<string>>();
  useEffect(() => {
    setPreviewed(undefined);
  }, [severity, reviewFilter, showReviewed, beforeTs]);

  const currentItems = useMemo(() => {
    if (!reviewItems || !severity) return null;
    const rows = reviewFilter?.showAll
      ? reviewItems.all
      : reviewItems[severity];
    return showReviewed
      ? rows
      : rows.filter((row) => !row.has_been_reviewed || previewed?.has(row.id));
  }, [severity, reviewFilter, showReviewed, reviewItems, previewed]);

  // review summary

  const { data: reviewSummary, mutate: updateSummary } = useSWR<ReviewSummary>(
    timezone
      ? [
          "review/summary",
          {
            timezone: timezone,
            cameras: reviewCamerasParam,
            labels: reviewSearchParams["labels"] ?? null,
            zones: reviewSearchParams["zones"] ?? null,
          },
        ]
      : null,
    {
      revalidateOnFocus: true,
      refreshInterval: 30000,
      revalidateOnReconnect: false,
    },
  );

  const reloadData = useCallback(() => {
    setBeforeTs(Date.now() / 1000);
    void updateSummary();
    // A fixed day keeps the same SWR key when beforeTs changes.
    if (reviewSearchParams["after"] != undefined) void updateSegments();
  }, [updateSummary, reviewSearchParams, updateSegments]);

  // recordings summary

  const { data: recordingsSummary } = useSWR<RecordingsSummary>(
    timezone
      ? [
          "recordings/summary",
          {
            timezone: timezone,
            cameras: reviewCamerasParam,
          },
        ]
      : null,
  );

  // preview videos
  const previewTimes = useMemo(() => {
    const startDate = new Date(selectedTimeRange.after * 1000);
    startDate.setUTCMinutes(0, 0, 0);

    const endDate = new Date(selectedTimeRange.before * 1000);
    endDate.setHours(endDate.getHours() + 1, 0, 0, 0);

    return {
      after: startDate.getTime() / 1000,
      before: endDate.getTime() / 1000,
    };
  }, [selectedTimeRange]);

  const allPreviews = useCameraPreviews(
    previewTimes ?? { after: 0, before: 0 },
    {
      fetchPreviews: previewTimes != undefined,
      refreshOnHourRollover: true,
    },
  );

  // review status

  const markItemsAsReviewed = useCallback(
    async (
      currentItems: ReviewSegment[],
      itemsToMarkReviewed: ReviewSegment[] | undefined = undefined,
    ) => {
      if (currentItems.length == 0) {
        return;
      }

      const ids = changedReviewIds(
        itemsToMarkReviewed ?? currentItems.filter((seg) => seg.end_time),
        true,
      );
      if (ids.length === 0) {
        return;
      }

      const saved = await markReviewedWithUndo(ids, true, reloadData);
      if (!saved) {
        return;
      }

      void updateSegments((data) => markSavedReviews(data, ids), {
        revalidate: false,
        populateCache: true,
      });
      if (reviewSearchParams["after"] != undefined) {
        // Keep the acknowledged cards in this fixed grid until Undo or refresh.
        // Reading the day again immediately can replace the just-saved status.
        setPreviewed((previous) => new Set([...(previous ?? []), ...ids]));
        void updateSummary();
      } else {
        reloadData();
      }
    },
    [reloadData, reviewSearchParams, updateSegments, updateSummary],
  );

  const pendingReviews = useRef(new Set<string>());
  const latestReviews = useRef(reviews);
  useEffect(() => {
    latestReviews.current = reviews;
  }, [reviews]);
  const markItemAsReviewed = useCallback(
    async (review: ReviewSegment) => {
      const { id } = review;
      if (review.has_been_reviewed || pendingReviews.current.has(id)) return;

      pendingReviews.current.add(id);
      try {
        await axios.post("reviews/viewed", { ids: [id], reviewed: true });
      } catch {
        toast.error(t("spotlights.toast.failed", { ns: "fork" }), {
          position: "top-center",
        });
        return;
      } finally {
        pendingReviews.current.delete(id);
      }

      // SWR's bound mutations follow the active key, even if the filter
      // changed while this request was in flight.
      const current = latestReviews.current?.find((row) => row.id === id);
      if (!mounted.current || !current || current.has_been_reviewed) return;
      setPreviewed((previous) => new Set(previous).add(id));
      void updateSegments((data) => markSavedReviews(data, [id]), {
        revalidate: false,
        populateCache: true,
      });
      void updateSummary((data) => reviewedSummary(data, current, timezone), {
        revalidate: false,
        populateCache: true,
      });
    },
    [t, timezone, updateSegments, updateSummary],
  );

  // selected items

  const selectedReviewData = useMemo(() => {
    if (!recording) {
      return undefined;
    }

    if (!config) {
      return undefined;
    }

    if (!reviews) {
      return undefined;
    }

    setStartTime(recording.startTime);
    const allCameras = reviewFilter?.cameras ?? reviewCameras;

    return {
      camera: recording.camera,
      start_time: recording.startTime,
      allCameras: allCameras,
    };

    // previews will not update after item is selected
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [recording, reviews]);

  if (!timezone) {
    return <ActivityIndicator />;
  }

  if (recording) {
    if (!selectedReviewData) {
      return reviewsError ? (
        <ErrorState
          error={reviewsError}
          onRetry={wrapAsync(() => updateSegments())}
        />
      ) : (
        <ActivityIndicator />
      );
    } else {
      return (
        <RecordingView
          key={selectedTimeRange.before}
          startCamera={selectedReviewData.camera}
          startTime={selectedReviewData.start_time}
          allCameras={selectedReviewData.allCameras}
          reviewItems={reviews}
          reviewSummary={reviewSummary}
          allPreviews={allPreviews}
          timeRange={selectedTimeRange}
          filter={reviewFilter}
          updateFilter={onUpdateFilter}
          refreshData={reloadData}
          onMotionSearch={(camera) => {
            setMotionSearchCamera(camera);
            setRecording(undefined);
          }}
        />
      );
    }
  } else {
    // fork: a failed review fetch offers a retry instead of an empty timeline
    if (!motionSearchCamera && reviewsError) {
      return (
        <ErrorState
          error={reviewsError}
          onRetry={wrapAsync(() => updateSegments())}
        />
      );
    }
    return motionSearchCamera ? (
      !config || !selectedMotionSearchCamera ? (
        <ActivityIndicator />
      ) : (
        <MotionSearchView
          config={config}
          cameras={reviewCameras}
          selectedCamera={selectedMotionSearchCamera}
          onCameraSelect={handleMotionSearchCameraSelect}
          cameraLocked={true}
          selectedDay={motionSearchDay}
          onDaySelect={handleMotionSearchDaySelect}
          timeRange={motionSearchTimeRange}
          timezone={timezone}
          onBack={closeMotionSearch}
        />
      )
    ) : (
      <EventView
        reviewItems={reviewItems}
        currentReviewItems={currentItems}
        reviewSummary={reviewSummary}
        recordingsSummary={recordingsSummary}
        relevantPreviews={allPreviews}
        timeRange={selectedTimeRange}
        filter={reviewFilter}
        severity={severity ?? "alert"}
        startTime={startTime}
        showReviewed={showReviewed ?? false}
        setShowReviewed={setShowReviewed}
        setSeverity={setSeverity}
        markItemAsReviewed={wrapAsync(markItemAsReviewed)}
        markItemsAsReviewed={wrapAsync(markItemsAsReviewed)}
        onOpenRecording={(start) => {
          requestedReview.current++;
          setRecording(start);
        }}
        motionPreviewsCamera={motionPreviewsCamera ?? null}
        setMotionPreviewsCamera={(camera) =>
          setMotionPreviewsCamera(camera ?? undefined)
        }
        setMotionSearchCamera={setMotionSearchCamera}
        pullLatestData={reloadData}
        updateFilter={onUpdateFilter}
      />
    );
  }
}
