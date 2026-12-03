import { fireEvent, render, screen } from "@testing-library/react";
import { getDefaultRegistry } from "@rjsf/core";
import type { RJSFSchema, WidgetProps } from "@rjsf/utils";
import { createSchemaUtils } from "@rjsf/utils";
import validator from "@rjsf/validator-ajv8";
import { expect, it, vi } from "vitest";
import { FfmpegArgsWidget } from "../FfmpegArgsWidget";

// UI159 (upstream #25145): a field whose value is the schema default shows
// Default, and choosing Default only deletes a saved value that differs
// from the default

vi.mock("swr", () => ({
  default: () => ({ data: { input_args: ["preset-rtsp-generic"] } }),
}));
vi.mock("react-i18next", () => ({
  useTranslation: () => ({
    t: (key: string) => key,
    i18n: { exists: () => false },
  }),
}));

const DEFAULT_INPUT = "preset-rtsp-generic";

const rootSchema: RJSFSchema = {
  properties: { input_args: { default: DEFAULT_INPUT } },
};

function props(
  id: string,
  value: unknown,
  formContext: Record<string, unknown>,
  options: WidgetProps["options"],
  schema: RJSFSchema = {},
): WidgetProps {
  return {
    id,
    name: id,
    label: id,
    value,
    schema: {},
    options,
    registry: {
      ...getDefaultRegistry(),
      schemaUtils: createSchemaUtils(validator, {}),
      rootSchema: schema,
      formContext,
    },
    onChange: vi.fn(),
    onBlur: vi.fn(),
    onFocus: vi.fn(),
  };
}

const radio = (name: string) =>
  screen.getByRole("radio", { name: "configForm.ffmpegArgs." + name });

const globalInputArgs = (value: unknown, saved: unknown) =>
  props(
    "root_input_args",
    value,
    { level: "global", baselineFormData: { input_args: saved } },
    { ffmpegPresetField: "input_args" },
    rootSchema,
  );

it("shows Default for the schema default and keeps it when chosen again", () => {
  const input = globalInputArgs(DEFAULT_INPUT, DEFAULT_INPUT);
  render(<FfmpegArgsWidget {...input} />);
  expect(radio("default")).toBeChecked();

  fireEvent.click(radio("manual"));
  fireEvent.click(radio("default"));

  expect(input.onChange).toHaveBeenLastCalledWith(DEFAULT_INPUT);
});

it("deletes saved arguments that differ from the default", () => {
  const input = globalInputArgs("-in 1", "-in 1");
  render(<FfmpegArgsWidget {...input} />);
  expect(radio("manual")).toBeChecked();

  fireEvent.click(radio("default"));

  expect(input.onChange).toHaveBeenLastCalledWith(undefined);
});

it("shows Default for an unset field without a schema default", () => {
  const input = props(
    "root_input_args",
    undefined,
    { level: "global" },
    { ffmpegPresetField: "input_args" },
  );
  render(<FfmpegArgsWidget {...input} />);

  expect(radio("default")).toBeChecked();
});

it("keeps an empty camera record_sub list when using the global setting", () => {
  const input = props(
    "root_output_args_record_sub",
    "-c copy",
    {
      level: "camera",
      baselineFormData: { output_args: { record_sub: "-c copy" } },
      globalValue: { output_args: { record_sub: [] } },
    },
    { ffmpegPresetField: "output_args.record_sub" },
  );
  render(<FfmpegArgsWidget {...input} />);

  fireEvent.click(radio("useGlobalSetting"));

  expect(input.onChange).toHaveBeenLastCalledWith([]);
});
