import axios from "axios";
import { mutate } from "swr";
import type {
  ExportCase,
  ExportStreamSelection,
  StartExportResponse,
} from "@/types/export";
import type { TimeRange } from "@/types/timeline";

type RecordingExport = {
  camera: string;
  range: TimeRange;
  name: string;
  stream: ExportStreamSelection;
  selectedCaseId?: string;
  singleNewCaseName: string;
  singleNewCaseDescription: string;
  setSelectedCaseId: (id: string) => void;
};

export async function queueRecordingExport({
  camera,
  range,
  name,
  stream,
  selectedCaseId,
  singleNewCaseName,
  singleNewCaseDescription,
  setSelectedCaseId,
}: RecordingExport) {
  let caseId = selectedCaseId;
  if (caseId === "new" && singleNewCaseName.trim()) {
    const { data } = await axios.post<ExportCase>("cases", {
      name: singleNewCaseName.trim(),
      description: singleNewCaseDescription.trim() || undefined,
    });
    // Creating a case and queuing footage are separate requests. Keep the
    // created case selected if the queue is full and the user tries again.
    caseId = data.id;
    setSelectedCaseId(caseId);
    void mutate("cases");
  } else if (caseId === "new" || caseId === "none") {
    caseId = undefined;
  }

  await axios.post<StartExportResponse>(
    `export/${camera}/start/${Math.round(range.after)}/end/${Math.round(range.before)}`,
    { source: "recordings", name, export_case_id: caseId, stream },
  );
}
