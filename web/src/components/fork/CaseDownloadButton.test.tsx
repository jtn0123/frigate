import { render, screen } from "@testing-library/react";
import { expect, it, vi } from "vitest";
import CaseDownloadButton from "./CaseDownloadButton";

vi.mock("react-i18next", () => ({
  useTranslation: () => ({ t: () => "Download" }),
}));
const finished = {
  id: "export",
  camera: "front",
  name: "Finished",
  date: 1,
  video_path: "clip",
  thumb_path: "thumb",
  in_progress: false,
};
const queued = {
  id: "job",
  camera: "yard",
  export_case_id: "case",
  job_type: "export",
  status: "queued",
  request_start_time: 1,
  request_end_time: 2,
};
const props = { caseId: "case", exports: [finished], isMobile: false };

it("waits for jobs on all cameras and every export row before exposing the archive link", () => {
  const { rerender } = render(
    <CaseDownloadButton {...props} activeJobs={undefined} />,
  );
  expect(screen.getByRole("button")).toBeDisabled();
  rerender(<CaseDownloadButton {...props} activeJobs={[queued]} />);
  expect(screen.getByRole("button")).toBeDisabled();
  rerender(
    <CaseDownloadButton
      {...props}
      activeJobs={[]}
      exports={[finished, { ...finished, in_progress: true }]}
    />,
  );
  expect(screen.getByRole("button")).toBeDisabled();
  rerender(
    <CaseDownloadButton
      {...props}
      isMobile
      activeJobs={[{ ...queued, export_case_id: "other" }]}
    />,
  );
  expect(screen.getByRole("link", { name: "Download" })).toHaveAttribute(
    "href",
    expect.stringContaining("api/cases/case/download"),
  );
  rerender(
    <CaseDownloadButton {...props} exports={[]} activeJobs={[queued]} />,
  );
  expect(screen.getByRole("button")).toBeDisabled();
  rerender(<CaseDownloadButton {...props} exports={[]} activeJobs={[]} />);
  expect(screen.queryByRole("link")).toBeNull();
  expect(screen.queryByRole("button")).toBeNull();
});
