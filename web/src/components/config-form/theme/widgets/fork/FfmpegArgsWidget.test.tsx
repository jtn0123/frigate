import { fireEvent, render, screen } from "@testing-library/react";
import { getDefaultRegistry } from "@rjsf/core";
import type { WidgetProps } from "@rjsf/utils";
import { createSchemaUtils } from "@rjsf/utils";
import validator from "@rjsf/validator-ajv8";
import { describe, expect, it, vi } from "vitest";
import { FfmpegArgsWidget } from "../FfmpegArgsWidget";
import { GenAIModelWidget } from "../GenAIModelWidget";

vi.mock("swr", () => ({
  default: () => ({
    data: { hwaccel_args: ["preset-vaapi"], input_args: ["preset-rtsp"] },
  }),
}));
vi.mock("react-i18next", () => ({
  useTranslation: () => ({
    t: (key: string) => key,
    i18n: { exists: () => false },
  }),
}));

function props(
  id: string,
  value: unknown,
  formContext: Record<string, unknown>,
): WidgetProps {
  return {
    id,
    name: id,
    label: id,
    value,
    schema: {},
    options: { ffmpegPresetField: "hwaccel_args" },
    registry: {
      ...getDefaultRegistry(),
      schemaUtils: createSchemaUtils(validator, {}),
      formContext,
    },
    onChange: vi.fn(),
    onBlur: vi.fn(),
    onFocus: vi.fn(),
  };
}

const radio = (name: string) =>
  screen.getByRole("radio", { name: "configForm.ffmpegArgs." + name });

describe("FFmpeg argument modes", () => {
  it("restores saved list arguments after an RJSF string/list remount", () => {
    const list = ["-hwaccel", "vaapi"];
    const input = props("root_hwaccel_args", list, {
      level: "global",
      baselineFormData: { hwaccel_args: list },
    });
    const { rerender } = render(<FfmpegArgsWidget {...input} key="array" />);
    expect(screen.getByRole("textbox")).toHaveValue("-hwaccel vaapi");
    fireEvent.click(radio("auto"));
    expect(input.onChange).toHaveBeenLastCalledWith("auto");
    rerender(<FfmpegArgsWidget {...input} value="auto" key="string" />);
    expect(radio("auto")).toBeChecked();
    fireEvent.click(radio("disabled"));
    expect(input.onChange).toHaveBeenLastCalledWith([]);
    rerender(<FfmpegArgsWidget {...input} value={[]} key="array" />);
    expect(radio("disabled")).toBeChecked();
    fireEvent.click(radio("manual"));
    expect(input.onChange).toHaveBeenLastCalledWith(list);
    rerender(<FfmpegArgsWidget {...input} />);
    fireEvent.change(screen.getByRole("textbox"), { target: { value: "" } });
    expect(input.onChange).toHaveBeenLastCalledWith("");
    rerender(<FfmpegArgsWidget {...input} value="" />);
    expect(screen.getByRole("textbox")).toHaveValue("");
  });

  it("recognizes a pending manual clear after returning to a camera whose global args are empty", () => {
    const input = props("root_camera_manual", "", {
      level: "camera",
      globalValue: { hwaccel_args: "" },
      baselineFormData: { hwaccel_args: "-hwaccel vaapi" },
    });
    render(<FfmpegArgsWidget {...input} />);
    expect(radio("manual")).toBeChecked();
    expect(screen.getByRole("textbox")).toHaveValue("");
  });

  it("restores inherited export arguments from the camera when undoing Disabled", () => {
    const list = ["-hwaccel", "vaapi"];
    const input = props("root_export_hwaccel_args", list, {
      level: "camera",
      cameraName: "front",
      baselineFormData: { export: { hwaccel_args: list } },
      globalValue: { export: { hwaccel_args: "preset-vaapi" } },
      fullCameraConfig: { ffmpeg: { hwaccel_args: list } },
    });
    input.options = {
      ...input.options,
      ffmpegGlobalFieldPath: "export.hwaccel_args",
      cameraFallbackPath: "ffmpeg.hwaccel_args",
    };
    const { rerender } = render(<FfmpegArgsWidget {...input} />);
    expect(radio("useGlobalSetting")).toBeChecked();
    fireEvent.click(radio("disabled"));
    rerender(<FfmpegArgsWidget {...input} value={[]} />);
    fireEvent.click(radio("useGlobalSetting"));
    expect(input.onChange).toHaveBeenLastCalledWith(list);
  });

  it("keeps an intentional camera override and an unset list in their chosen modes", () => {
    const input = props("root_camera_args", [], {
      level: "camera",
      baselineFormData: { hwaccel_args: [] },
      globalValue: { hwaccel_args: "preset-vaapi" },
    });
    const { rerender } = render(<FfmpegArgsWidget {...input} />);
    expect(radio("disabled")).toBeChecked();
    fireEvent.click(radio("preset"));
    expect(input.onChange).toHaveBeenLastCalledWith("preset-vaapi");
    rerender(<FfmpegArgsWidget {...input} value="preset-vaapi" key="string" />);
    expect(radio("preset")).toBeChecked();
    fireEvent.click(radio("useGlobalSetting"));
    expect(input.onChange).toHaveBeenLastCalledWith(undefined);
    rerender(<FfmpegArgsWidget {...input} key="array" />);
    expect(radio("useGlobalSetting")).toBeChecked();
  });

  it("keeps an empty Manual field editable without copying the camera's baseline into an input", () => {
    const input = props("root_inputs_0_input_args", "preset-rtsp", {
      level: "camera",
      baselineFormData: { input_args: ["-old"] },
    });
    input.options = { ffmpegPresetField: "input_args", allowInherit: true };
    const { rerender } = render(<FfmpegArgsWidget {...input} />);
    fireEvent.click(radio("manual"));
    expect(input.onChange).toHaveBeenLastCalledWith("");
    rerender(<FfmpegArgsWidget {...input} value="" />);
    expect(screen.getByRole("textbox")).toHaveValue("");
  });
});

it("clears a provider-specific model on switch and preserves the restored saved pair on undo", () => {
  const entry = { provider: "openai", model: "saved" };
  const input = props("root_cloud_model", "saved", {
    formData: { cloud: entry },
    fullConfig: { genai: { cloud: entry } },
  });
  const { rerender } = render(<GenAIModelWidget {...input} />);
  const switched = {
    ...input.registry,
    formContext: {
      fullConfig: { genai: { cloud: entry } },
      formData: { cloud: { ...entry, provider: "ollama" } },
    },
  };
  rerender(<GenAIModelWidget {...input} registry={switched} />);
  expect(input.onChange).toHaveBeenCalledExactlyOnceWith(undefined);
  rerender(<GenAIModelWidget {...input} />);
  expect(input.onChange).toHaveBeenCalledTimes(1);
});
