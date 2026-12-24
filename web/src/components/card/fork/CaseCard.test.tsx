import "@testing-library/jest-dom/vitest";
import { fireEvent, render, screen } from "@testing-library/react";
import { beforeEach, describe, expect, it, vi } from "vitest";
import type { Export } from "@/types/export";
import { CaseCard } from "../ExportCard";

const page = vi.hoisted(() => ({ admin: true, share: vi.fn() }));
vi.mock("react-i18next", async (original) => ({
  ...(await original<typeof import("react-i18next")>()),
  useTranslation: () => ({ t: (key: string) => key }),
}));
vi.mock("@/hooks/use-is-admin", () => ({ useIsAdmin: () => page.admin }));
vi.mock("@/utils/browserUtil", () => ({ shareOrCopy: page.share }));

const clip = (in_progress = false) =>
  ({ id: "clip", camera: "front", thumb_path: "", in_progress }) as Export;
const exportCase = { id: "case", name: "Delivery", description: "" };

function openMenu(exports: Export[], hasPendingJobs = false) {
  const props = { onSelect: vi.fn(), onEdit: vi.fn(), onDelete: vi.fn() };
  render(
    <CaseCard
      className=""
      exportCase={exportCase as never}
      exports={exports}
      hasPendingJobs={hasPendingJobs}
      {...props}
    />,
  );
  fireEvent.keyDown(
    screen.getByRole("button", { name: "tooltip.caseOptions" }),
    { key: "Enter" },
  );
  return props;
}
const item = (name: string) =>
  screen.queryByRole("menuitem", { name: `tooltip.${name}` });

describe("export case menu", () => {
  beforeEach(() => {
    page.admin = true;
    page.share.mockReset();
  });

  it("downloads a finished case", () => {
    openMenu([clip()]);
    expect(item("downloadCase")).toHaveAttribute(
      "href",
      expect.stringMatching(/api\/cases\/case\/download$/),
    );
  });

  it.each([
    ["an export is encoding", [clip(true)], false],
    ["a job is queued", [clip()], true],
  ])("waits while %s", (_name, exports, pending) => {
    openMenu(exports, pending);
    expect(item("downloadCase")).toHaveAttribute("data-disabled");
    expect(item("downloadCase")).not.toHaveAttribute("href");
  });

  it("has nothing to download in an empty case", () => {
    openMenu([]);
    expect(item("downloadCase")).toBeNull();
  });

  it.each(["editCase", "deleteCase", "shareCase"])(
    "%s does not open the case",
    (name) => {
      const props = openMenu([clip()]);
      fireEvent.click(item(name)!);
      expect(props.onSelect).not.toHaveBeenCalled();
      const target = {
        editCase: props.onEdit,
        deleteCase: props.onDelete,
        shareCase: page.share,
      }[name];
      expect(target).toHaveBeenCalledOnce();
    },
  );

  it("offers viewers no changes", () => {
    page.admin = false;
    openMenu([clip()]);
    expect(item("shareCase")).toBeVisible();
    expect(item("editCase")).toBeNull();
    expect(item("deleteCase")).toBeNull();
  });
});
