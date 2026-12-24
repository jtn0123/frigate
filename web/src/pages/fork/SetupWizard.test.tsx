import { cleanup, fireEvent, render, screen } from "@testing-library/react";
import { afterEach, beforeEach, expect, it, vi } from "vitest";

import SetupWizard from "@/pages/SetupWizard";
import { isSetupDismissed } from "@/utils/setupWizard";

const server = vi.hoisted(() => ({ authEnabled: true }));
vi.mock("swr", () => ({
  default: () => ({ data: { auth: { enabled: server.authEnabled } } }),
}));

const theme = vi.hoisted(() => ({
  theme: "system",
  systemTheme: "dark",
  setTheme: vi.fn(),
}));
vi.mock("@/context/theme-provider", () => ({ useTheme: () => theme }));

type StepProps = Record<string, unknown>;

// Each step shows the props the wizard hands it and offers its callbacks
vi.mock("@/components/setup/SetupAccount", () => ({
  default: ({ onNext, onBack }: Record<string, () => void>) => (
    <div>
      account
      <button onClick={onNext}>next</button>
      <button onClick={onBack}>back</button>
    </div>
  ),
}));
vi.mock("@/components/setup/SetupCamera", () => ({
  default: ({
    onNext,
  }: {
    onNext: (names?: string[], codecs?: Record<string, string>) => void;
  }) => (
    <div>
      camera
      <button onClick={() => onNext()}>skip</button>
      <button onClick={() => onNext(["porch"], { porch: "h264" })}>
        add porch
      </button>
      <button onClick={() => onNext(["porch", "yard"], { yard: "hevc" })}>
        add yard
      </button>
    </div>
  ),
}));
vi.mock("@/components/setup/SetupDetector", () => ({
  default: ({
    cameraCount,
    onNext,
    onBack,
    onSkip,
  }: {
    cameraCount: number;
    onNext: (key: string) => void;
    onBack: () => void;
    onSkip: (key?: string) => void;
  }) => (
    <div>
      detector for {cameraCount}
      <button onClick={() => onNext("gpu")}>next</button>
      <button onClick={() => onSkip("nvidia")}>skip</button>
      <button onClick={onBack}>back</button>
    </div>
  ),
}));
vi.mock("@/components/setup/SetupHwAccel", () => ({
  default: ({
    onNext,
    onBack,
    onSkip,
    ...props
  }: StepProps & {
    onNext: (saved: boolean) => void;
    onBack: () => void;
    onSkip: () => void;
  }) => (
    <div>
      <output>{JSON.stringify(props)}</output>
      <button onClick={() => onNext(false)}>next</button>
      <button onClick={onSkip}>skip</button>
      <button onClick={onBack}>back</button>
    </div>
  ),
}));
vi.mock("@/components/setup/SetupRecording", () => ({
  default: ({ onNext, onSkip }: Record<string, () => void>) => (
    <div>
      recording
      <button onClick={onNext}>next</button>
      <button onClick={onSkip}>skip</button>
    </div>
  ),
}));
vi.mock("@/components/setup/SetupComplete", () => ({
  default: ({ onBack: _onBack, ...props }: StepProps) => (
    <output>{JSON.stringify(props)}</output>
  ),
}));

const click = (...names: string[]) =>
  names.forEach((name) =>
    fireEvent.click(screen.getByRole("button", { name })),
  );
const START = "setupWizard.welcome.getStarted";
const props = () =>
  JSON.parse(screen.getByRole("status").textContent) as StepProps;

beforeEach(() => {
  server.authEnabled = true;
  localStorage.clear();
  vi.clearAllMocks();
});
afterEach(() => {
  cleanup();
  vi.unstubAllGlobals();
});

it("carries the choices of each step to the summary", () => {
  render(<SetupWizard />);
  click(START, "next", "add porch");
  expect(screen.getByText(/detector for 1/)).toBeTruthy();

  // going back to add another keeps the first camera and its codec
  click("back", "add yard", "next");
  expect(props()).toEqual({
    detectorHardwareKey: "gpu",
    detectCodecs: { porch: "h264", yard: "hevc" },
  });

  click("next", "next");
  expect(props()).toEqual({
    cameraNames: ["porch", "yard"],
    configuredSteps: {
      camera: true,
      detector: true,
      hwaccel: true,
      recording: true,
    },
    restartRequired: true,
  });
});

it("asks for no restart when only cameras were added", () => {
  render(<SetupWizard />);
  click(START, "next", "add porch", "skip");
  // a skipped detector still tells the next step which hardware there is
  expect(props()["detectorHardwareKey"]).toBe("nvidia");

  click("next", "skip");
  expect(props()).toMatchObject({
    cameraNames: ["porch"],
    configuredSteps: { camera: true, detector: false, recording: false },
    restartRequired: false,
  });
});

it("can be walked through without setting anything up", () => {
  render(<SetupWizard />);
  click(START, "next", "skip", "skip", "skip", "skip");

  expect(props()).toMatchObject({ cameraNames: [], restartRequired: false });
});

it("leaves out the account step without sign-in", () => {
  server.authEnabled = false;
  render(<SetupWizard />);
  click(START);

  expect(screen.queryByText("account")).toBeNull();
  expect(screen.getByRole("button", { name: "add porch" })).toBeTruthy();
});

it("remembers that setup was skipped", () => {
  vi.stubGlobal("location", { href: "/setup" });
  render(<SetupWizard />);
  click("setupWizard.welcome.skipSetup");

  expect(isSetupDismissed()).toBe(true);
  expect(window.location.href).toBe("/");
});

it("switches away from the theme in use", () => {
  render(<SetupWizard />);
  click("menu.darkMode.light");

  expect(theme.setTheme).toHaveBeenCalledWith("light");
});
