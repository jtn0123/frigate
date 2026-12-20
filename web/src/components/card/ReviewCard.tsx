import { sortedStrings } from "@/utils/stringSort";
import { baseUrl } from "@/api/baseUrl";
import { useFormattedTimestamp, use24HourTime } from "@/hooks/use-date-utils";
import { FrigateConfig } from "@/types/frigateConfig";
import { REVIEW_PADDING, ReviewSegment } from "@/types/review";
import { getIconForLabel } from "@/utils/iconUtil";
import { isDesktop, isIOS, isSafari } from "react-device-detect";
import useSWR from "swr";
import TimeAgo from "../dynamic/TimeAgo";
import { memo, useCallback, useRef, useState } from "react";
import useImageLoaded from "@/hooks/use-image-loaded";
import ImageLoadingIndicator from "../indicators/ImageLoadingIndicator";
import { FaCompactDisc } from "react-icons/fa";
import { FaCircleCheck } from "react-icons/fa6";
import { HiTrash } from "react-icons/hi";
import { wrapAsync } from "@/utils/promise";
import {
  ContextMenu,
  ContextMenuContent,
  ContextMenuItem,
  ContextMenuTrigger,
} from "../ui/context-menu";
import {
  AlertDialog,
  AlertDialogAction,
  AlertDialogCancel,
  AlertDialogContent,
  AlertDialogDescription,
  AlertDialogFooter,
  AlertDialogHeader,
  AlertDialogTitle,
} from "../ui/alert-dialog";
import { Drawer, DrawerContent, DrawerTitle } from "../ui/drawer";
import axios from "axios";
import { toast } from "sonner";
import useKeyboardListener from "@/hooks/use-keyboard-listener";
import { Tooltip, TooltipContent, TooltipTrigger } from "../ui/tooltip";
import { Button, buttonVariants } from "../ui/button";
import { Trans, useTranslation } from "react-i18next";
import { cn } from "@/lib/utils";
import { LuCircle } from "react-icons/lu";
import { MdAutoAwesome } from "react-icons/md";
import { GenAISummaryDialog } from "../overlay/chip/GenAISummaryChip";
import { getTranslatedLabel } from "@/utils/i18n";
import { formatList } from "@/utils/stringUtil";
import { onActivate } from "@/utils/fork/a11y";
import { resolveCameraName } from "@/hooks/use-camera-friendly-name";

type ReviewCardProps = {
  event: ReviewSegment;
  activeReviewItem?: ReviewSegment;
  onClick?: (event: ReviewSegment) => void;
};
function ReviewCard({
  event,
  activeReviewItem,
  onClick,
}: Readonly<ReviewCardProps>) {
  const { t } = useTranslation(["components/dialog"]);
  const { data: config } = useSWR<FrigateConfig>("config");
  const [imgRef, imgLoaded, onImgLoad] = useImageLoaded();
  const is24Hour = use24HourTime(config);
  const formattedDate = useFormattedTimestamp(
    event.start_time,
    is24Hour
      ? t("time.formattedTimestampHourMinute.24hour", { ns: "common" })
      : t("time.formattedTimestampHourMinute.12hour", { ns: "common" }),
    config?.ui.timezone,
  );

  const [optionsOpen, setOptionsOpen] = useState(false);
  const [deleteDialogOpen, setDeleteDialogOpen] = useState(false);
  const bypassDialogRef = useRef(false);

  // fork (UI99): the memo comparator cannot see writes to the event prop, so
  // the card keeps its own deleted and reviewed state
  const [deleted, setDeleted] = useState(false);
  const [reviewed, setReviewed] = useState(false);

  const onMarkAsReviewed = useCallback(async () => {
    await axios.post(`reviews/viewed`, { ids: [event.id] });
    setReviewed(true);
    setOptionsOpen(false);
  }, [event]);

  const onExport = useCallback(async () => {
    const endTime = event.end_time
      ? event.end_time + REVIEW_PADDING
      : Date.now() / 1000;

    const genAiTitle = event.data.metadata?.title?.trim();

    axios
      .post(
        `export/${event.camera}/start/${event.start_time - REVIEW_PADDING}/end/${endTime}`,
        {
          playback: "realtime",
          ...(genAiTitle ? { name: genAiTitle } : {}),
        },
      )
      .then((response) => {
        if (response.status < 300) {
          toast.success(t("export.toast.success"), {
            position: "top-center",
            action: (
              <a
                href={`${baseUrl}export`}
                target="_blank"
                rel="noopener noreferrer"
              >
                <Button>{t("export.toast.view")}</Button>
              </a>
            ),
          });
        }
      })
      .catch((error) => {
        const errorMessage =
          error.response?.data?.message || error.message || "Unknown error";
        toast.error(t("export.toast.error.failed", { error: errorMessage }), {
          position: "top-center",
        });
      });
    setOptionsOpen(false);
  }, [event, t]);

  const onDelete = useCallback(async () => {
    await axios.post(`reviews/delete`, { ids: [event.id] });
    setDeleted(true);
    setOptionsOpen(false);
  }, [event]);

  useKeyboardListener(["Shift"], (_, modifiers) => {
    bypassDialogRef.current = modifiers.shift;
    return false;
  });

  const handleDelete = useCallback(
    ({ shiftKey }: { shiftKey: boolean }) => {
      if (shiftKey) {
        void onDelete();
      } else {
        setDeleteDialogOpen(true);
      }
    },
    [onDelete],
  );

  const getEventType = (text: string) => {
    if (event.data.sub_labels?.includes(text)) return "manual";
    if (event.data.audio.includes(text)) return "audio";
    return "object";
  };

  const cameraName = resolveCameraName(config, event.camera);
  const cardLabel = t("review.card.open", {
    camera: cameraName,
    time: formattedDate,
  });

  const content = (
    <div
      className="relative flex w-full cursor-pointer flex-col gap-1.5"
      onClick={() => onClick?.(event)}
      role="button"
      tabIndex={0}
      onKeyDown={onActivate(() => onClick?.(event))}
      aria-label={cardLabel}
      onContextMenu={
        isDesktop
          ? undefined
          : (e) => {
              e.preventDefault();
              setOptionsOpen(true);
            }
      }
    >
      <ImageLoadingIndicator
        className="absolute inset-0"
        imgLoaded={imgLoaded}
      />
      <img
        ref={imgRef}
        className={cn(
          "size-full rounded-lg",
          activeReviewItem?.id == event.id &&
            "outline outline-[3px] -outline-offset-[2.8px] outline-selected duration-200",
          imgLoaded ? "visible" : "invisible",
        )}
        src={`${baseUrl}${event.thumb_path.replace("/media/frigate/", "")}`}
        alt={t("review.card.thumbnail", { camera: cameraName })}
        loading={isSafari ? "eager" : "lazy"}
        decoding="async"
        style={
          isIOS
            ? {
                WebkitUserSelect: "none",
                WebkitTouchCallout: "none",
              }
            : undefined
        }
        draggable={false}
        onLoad={() => {
          onImgLoad();
        }}
      />
      <div className="flex items-center justify-between">
        <Tooltip>
          <TooltipTrigger asChild>
            <div className="flex items-center gap-2">
              <LuCircle
                className={cn(
                  "size-2",
                  event.severity == "alert"
                    ? "fill-severity_alert text-severity_alert"
                    : "fill-severity_detection text-severity_detection",
                )}
              />
              <div className="flex items-center gap-1">
                {event.data.objects.map((object, idx) => (
                  <div
                    key={`${object}-${idx}`}
                    className="rounded-full bg-muted-foreground p-1"
                  >
                    {getIconForLabel(object, "object", "size-3 text-white")}
                  </div>
                ))}
                {event.data.audio.map((audio, idx) => (
                  <div
                    key={`${audio}-${idx}`}
                    className="rounded-full bg-muted-foreground p-1"
                  >
                    {getIconForLabel(audio, "audio", "size-3 text-white")}
                  </div>
                ))}
              </div>
              <div className="font-extra-light text-xs">{formattedDate}</div>
            </div>
          </TooltipTrigger>
          <TooltipContent className="smart-capitalize">
            {formatList(
              sortedStrings(
                [
                  ...new Set([
                    ...(event.data.objects || []),
                    ...(event.data.sub_labels || []),
                    ...(event.data.audio || []),
                  ]),
                ]
                  .filter(
                    (item) => item !== undefined && !item.includes("-verified"),
                  )
                  .map((text) => getTranslatedLabel(text, getEventType(text))),
              ),
            )}
          </TooltipContent>
        </Tooltip>
        <TimeAgo
          className="text-xs text-muted-foreground"
          time={event.start_time * 1000}
          dense
        />
      </div>
      {event.data.metadata?.title && (
        <GenAISummaryDialog review={event}>
          <div className="flex items-center gap-1.5 rounded bg-secondary/50 hover:underline">
            <MdAutoAwesome className="size-3 shrink-0 text-primary" />
            <span className="truncate text-xs text-primary">
              {event.data.metadata.title}
            </span>
          </div>
        </GenAISummaryDialog>
      )}
    </div>
  );

  if (deleted || event.id == "") {
    return;
  }

  if (isDesktop) {
    return (
      <>
        <AlertDialog
          open={deleteDialogOpen}
          onOpenChange={() => setDeleteDialogOpen(!deleteDialogOpen)}
        >
          <AlertDialogContent>
            <AlertDialogHeader>
              <AlertDialogTitle>
                {t("recording.confirmDelete.title")}
              </AlertDialogTitle>
            </AlertDialogHeader>
            <AlertDialogDescription>
              <Trans ns="components/dialog">
                recording.confirmDelete.title
              </Trans>
            </AlertDialogDescription>
            <AlertDialogFooter>
              <AlertDialogCancel onClick={() => setOptionsOpen(false)}>
                {t("button.cancel", { ns: "common" })}
              </AlertDialogCancel>
              <AlertDialogAction
                className={buttonVariants({ variant: "destructive" })}
                onClick={wrapAsync(onDelete)}
              >
                {t("button.delete", { ns: "common" })}
              </AlertDialogAction>
            </AlertDialogFooter>
          </AlertDialogContent>
        </AlertDialog>
        <ContextMenu key={event.id}>
          <ContextMenuTrigger asChild>{content}</ContextMenuTrigger>
          <ContextMenuContent>
            <ContextMenuItem onClick={wrapAsync(onExport)}>
              <div className="flex w-full cursor-pointer items-center justify-start gap-2 p-2">
                <FaCompactDisc className="text-secondary-foreground" />
                <div className="text-primary">
                  {t("recording.button.export")}
                </div>
              </div>
            </ContextMenuItem>
            {!event.has_been_reviewed && !reviewed && (
              <ContextMenuItem onClick={wrapAsync(onMarkAsReviewed)}>
                <div className="flex w-full cursor-pointer items-center justify-start gap-2 p-2">
                  <FaCircleCheck className="text-secondary-foreground" />
                  <div className="text-primary">
                    {t("recording.button.markAsReviewed")}
                  </div>
                </div>
              </ContextMenuItem>
            )}
            <ContextMenuItem onClick={handleDelete}>
              <div className="flex w-full cursor-pointer items-center justify-start gap-2 p-2">
                <HiTrash className="text-secondary-foreground" />
                <div className="text-primary">
                  {bypassDialogRef.current
                    ? t("recording.button.deleteNow")
                    : t("button.delete", { ns: "common" })}
                </div>
              </div>
            </ContextMenuItem>
          </ContextMenuContent>
        </ContextMenu>
      </>
    );
  }

  return (
    <>
      <AlertDialog
        open={deleteDialogOpen}
        onOpenChange={() => setDeleteDialogOpen(!deleteDialogOpen)}
      >
        <AlertDialogContent>
          <AlertDialogHeader>
            <AlertDialogTitle>
              {t("recording.confirmDelete.title")}
            </AlertDialogTitle>
          </AlertDialogHeader>
          <AlertDialogDescription>
            <Trans ns="components/dialog">
              recording.confirmDelete.desc.selected
            </Trans>
          </AlertDialogDescription>
          <AlertDialogFooter>
            <AlertDialogCancel onClick={() => setOptionsOpen(false)}>
              {t("button.cancel", { ns: "common" })}
            </AlertDialogCancel>
            <AlertDialogAction
              className={buttonVariants({ variant: "destructive" })}
              onClick={wrapAsync(onDelete)}
            >
              {t("button.delete", { ns: "common" })}
            </AlertDialogAction>
          </AlertDialogFooter>
        </AlertDialogContent>
      </AlertDialog>
      <Drawer open={optionsOpen} onOpenChange={setOptionsOpen}>
        {content}
        <DrawerContent>
          <DrawerTitle className="sr-only">
            {t("menu.actions", { ns: "common" })}
          </DrawerTitle>
          <div
            className="flex w-full items-center justify-start gap-2 p-2"
            onClick={wrapAsync(onExport)}
            role="button"
            tabIndex={0}
            onKeyDown={onActivate(wrapAsync(onExport))}
          >
            <FaCompactDisc className="text-secondary-foreground" />
            <div className="text-primary">{t("recording.button.export")}</div>
          </div>
          {!event.has_been_reviewed && !reviewed && (
            <div
              className="flex w-full items-center justify-start gap-2 p-2"
              onClick={wrapAsync(onMarkAsReviewed)}
              role="button"
              tabIndex={0}
              onKeyDown={onActivate(wrapAsync(onMarkAsReviewed))}
            >
              <FaCircleCheck className="text-secondary-foreground" />
              <div className="text-primary">
                {t("recording.button.markAsReviewed")}
              </div>
            </div>
          )}
          <div
            className="flex w-full items-center justify-start gap-2 p-2"
            onClick={handleDelete}
            role="button"
            tabIndex={0}
            onKeyDown={onActivate(handleDelete)}
          >
            <HiTrash className="text-secondary-foreground" />
            <div className="text-primary">
              {bypassDialogRef.current
                ? t("recording.button.deleteNow")
                : t("button.delete", { ns: "common" })}
            </div>
          </div>
        </DrawerContent>
      </Drawer>
    </>
  );
}

// Recording view re-renders on every playback tick; a card only needs to
// re-render when its own item, its active state or its callback changes.
const MemoizedReviewCard = memo(
  ReviewCard,
  (prev, next) =>
    prev.event === next.event &&
    prev.onClick === next.onClick &&
    (prev.activeReviewItem?.id === prev.event.id) ===
      (next.activeReviewItem?.id === next.event.id),
);

export default MemoizedReviewCard;
