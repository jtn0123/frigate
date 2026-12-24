import "@testing-library/jest-dom/vitest";
import {
  act,
  fireEvent,
  render,
  screen,
  waitFor,
} from "@testing-library/react";
import { beforeEach, describe, expect, it, vi } from "vitest";
import ImageEntry from "../ImageEntry";

const convert = vi.hoisted(() => vi.fn<(file: File) => Promise<File>>());
vi.mock("react-i18next", () => {
  const t = (key: string) => key;
  return { useTranslation: () => ({ t }) };
});
vi.mock("@/utils/heicUtil", async (original) => ({
  ...(await original<typeof import("@/utils/heicUtil")>()),
  convertHeicToJpeg: convert,
}));

const heic = () => new File(["x"], "alice.heic", { type: "image/heic" });
const jpeg = () => new File(["y"], "alice.jpg", { type: "image/jpeg" });

function setup() {
  const onSave = vi.fn<(file: File) => void>();
  const view = render(
    <ImageEntry onSave={onSave}>
      <button type="submit">save</button>
    </ImageEntry>,
  );
  const choose = (file: File) =>
    fireEvent.change(view.container.querySelector("input[type=file]")!, {
      target: { files: [file] },
    });
  return { onSave, choose, ...view };
}

describe("ImageEntry with HEIC photos", () => {
  beforeEach(() => {
    convert.mockReset();
    URL.createObjectURL = vi.fn(() => "blob:preview");
    URL.revokeObjectURL = vi.fn();
  });

  it("uploads the converted JPEG", async () => {
    const converted = jpeg();
    let finish: (file: File) => void = () => {};
    convert.mockReturnValue(new Promise((resolve) => (finish = resolve)));
    const { onSave, choose } = setup();
    choose(heic());

    expect(await screen.findByText("imageEntry.converting")).toBeVisible();
    fireEvent.click(screen.getByText("save"));
    await act(async () => finish(converted));
    expect(await screen.findByRole("img")).toBeVisible();
    expect(onSave).not.toHaveBeenCalled();

    fireEvent.click(screen.getByText("save"));
    await waitFor(() => expect(onSave).toHaveBeenCalledWith(converted));
  });

  it("says when a photo cannot be converted", async () => {
    convert.mockRejectedValue(new Error("bad file"));
    const { choose } = setup();
    choose(heic());

    expect(
      await screen.findByText("imageEntry.validation.heicConversionFailed"),
    ).toBeVisible();
    expect(screen.queryByRole("img")).toBeNull();
  });

  it("ignores a conversion that finishes after leaving", async () => {
    let finish: (file: File) => void = () => {};
    convert.mockReturnValue(new Promise((resolve) => (finish = resolve)));
    const { choose, unmount } = setup();
    choose(heic());
    await screen.findByText("imageEntry.converting");
    unmount();
    await act(async () => finish(jpeg()));

    expect(URL.createObjectURL).not.toHaveBeenCalled();
  });

  it("takes other images as they are, picked or pasted", async () => {
    const { choose, container } = setup();
    choose(jpeg());
    expect(await screen.findByRole("img")).toBeVisible();
    fireEvent.click(container.querySelector("button[type=button]")!);
    expect(screen.queryByRole("img")).toBeNull();

    fireEvent.paste(container.querySelector("fieldset")!, {
      clipboardData: {
        items: [{ type: "image/jpeg", getAsFile: () => jpeg() }],
      },
    });
    expect(await screen.findByRole("img")).toBeVisible();
    expect(convert).not.toHaveBeenCalled();
  });
});
