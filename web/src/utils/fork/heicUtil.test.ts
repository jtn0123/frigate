import { beforeEach, describe, expect, it, vi } from "vitest";
import { convertHeicToJpeg, isHeicFile } from "../heicUtil";

const heicTo = vi.hoisted(() => vi.fn<(options: unknown) => Promise<Blob>>());
vi.mock("heic-to", () => ({ heicTo }));

describe("HEIC images", () => {
  beforeEach(() => {
    heicTo.mockReset();
  });

  it.each([
    ["photo.bin", "image/heic", true],
    ["photo.HEIC", "", true],
    ["photo.heif", "", true],
    ["photo.jpg", "image/jpeg", false],
  ])("recognizes %s (%s)", (name, type, expected) => {
    expect(isHeicFile(new File(["x"], name, { type }))).toBe(expected);
  });

  it("converts to a JPEG file that keeps its name", async () => {
    heicTo.mockResolvedValue(new Blob(["jpeg"], { type: "image/jpeg" }));
    const source = new File(["x"], "alice.HEIC");
    const converted = await convertHeicToJpeg(source);

    expect(converted.name).toBe("alice.jpg");
    expect(converted.type).toBe("image/jpeg");
    expect(heicTo).toHaveBeenCalledWith(
      expect.objectContaining({ blob: source, type: "image/jpeg" }),
    );
  });
});
