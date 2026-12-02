import { useTranslation } from "react-i18next";
import { LuDownload } from "react-icons/lu";
import { baseUrl } from "@/api/baseUrl";
import { Button } from "@/components/ui/button";
import type { Export, ExportJob } from "@/types/export";

type Props = {
  caseId: string;
  exports: Export[];
  activeJobs: ExportJob[] | undefined;
  isMobile: boolean;
};

export default function CaseDownloadButton({
  caseId,
  exports,
  activeJobs,
  isMobile,
}: Readonly<Props>) {
  const { t } = useTranslation("common");
  const pending = activeJobs?.some((job) => job.export_case_id === caseId);
  if (!exports.length && !pending) return null;
  const ready =
    activeJobs !== undefined &&
    !pending &&
    exports.length > 0 &&
    exports.every((exp) => !exp.in_progress);
  const label = t("button.download");
  const content = (
    <>
      <LuDownload className="text-secondary-foreground" />
      {!isMobile && <div className="text-primary">{label}</div>}
    </>
  );
  return (
    <Button
      asChild={ready}
      disabled={!ready}
      className="flex items-center gap-2 p-2"
      size="sm"
      aria-label={label}
    >
      {ready ? (
        <a download href={`${baseUrl}api/cases/${caseId}/download`}>
          {content}
        </a>
      ) : (
        content
      )}
    </Button>
  );
}
