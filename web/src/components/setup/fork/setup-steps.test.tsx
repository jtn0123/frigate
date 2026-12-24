import {
  act,
  cleanup,
  fireEvent,
  render,
  screen,
  waitFor,
} from "@testing-library/react";
import type { ReactNode } from "react";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";

import SetupAccount from "@/components/setup/SetupAccount";
import SetupCamera from "@/components/setup/SetupCamera";
import SetupComplete from "@/components/setup/SetupComplete";
import SetupDetector from "@/components/setup/SetupDetector";
import SetupHwAccel from "@/components/setup/SetupHwAccel";
import SetupRecording from "@/components/setup/SetupRecording";
import { AuthContext } from "@/context/auth-state";
import type { DetectionHardware, HwaccelFamily } from "@/types/hardware";
import { isSetupDismissed } from "@/utils/setupWizard";

type Reply = { data?: unknown; error?: Error; isLoading?: boolean };

const server = vi.hoisted(() => ({
  replies: {} as Record<string, Reply>,
  keys: [] as (string | null)[],
  mutate: vi.fn(),
}));
vi.mock("swr", () => ({
  default: (key: string | null) => {
    server.keys.push(key);
    return {
      data: undefined,
      error: undefined,
      isLoading: false,
      mutate: server.mutate,
      ...(key ? server.replies[key] : {}),
    };
  },
}));

const http = vi.hoisted(() => ({
  get: vi.fn(),
  put: vi.fn(),
  post: vi.fn(),
}));
vi.mock("axios", () => ({ default: { ...http, isAxiosError: () => false } }));

const toast = vi.hoisted(() => ({ error: vi.fn() }));
vi.mock("sonner", () => ({ toast }));

vi.mock("react-i18next", async (importOriginal) => ({
  ...(await importOriginal<typeof import("react-i18next")>()),
  useTranslation: () => ({
    i18n: { language: "en-US" },
    t: (key: string, options?: Record<string, unknown>) =>
      options === undefined || "ns" in options
        ? key
        : `${key}:${JSON.stringify(options)}`,
  }),
}));

vi.mock("@/hooks/use-doc-domain", () => ({
  useDocDomain: () => ({ getLocaleDocUrl: (path: string) => `docs/${path}` }),
}));

const plus = vi.hoisted(() => ({ limit: undefined as string | undefined }));
vi.mock("@/hooks/use-plus-rate-limit", () => ({
  usePlusRateLimit: () => ({ getRateLimitMessage: () => plus.limit }),
}));

// Radix's menu needs layout that jsdom does not have
vi.mock("@/components/ui/select", () => ({
  Select: ({
    value,
    onValueChange,
    children,
  }: {
    value: string;
    onValueChange: (value: string) => void;
    children: ReactNode;
  }) => (
    <select
      aria-label="plus model"
      value={value}
      onChange={(event) => onValueChange(event.target.value)}
    >
      <option value="">none</option>
      {children}
    </select>
  ),
  SelectTrigger: () => null,
  SelectValue: () => null,
  SelectContent: ({ children }: { children: ReactNode }) => <>{children}</>,
  SelectItem: ({ value, children }: { value: string; children: ReactNode }) => (
    <option value={value}>{children}</option>
  ),
}));

vi.mock("@/components/settings/CameraWizardDialog", () => ({
  default: ({
    open,
    onClose,
    onCameraAdded,
  }: {
    open: boolean;
    onClose: () => void;
    onCameraAdded: (camera: { name: string; detectCodec?: string }) => void;
  }) =>
    open ? (
      <div role="dialog">
        <button
          onClick={() => onCameraAdded({ name: "porch", detectCodec: "hevc" })}
        >
          add porch
        </button>
        <button onClick={() => onCameraAdded({ name: "yard" })}>
          add yard
        </button>
        <button onClick={onClose}>close dialog</button>
      </div>
    ) : null,
}));

vi.mock("@/components/overlay/SetPasswordDialog", () => ({
  default: ({
    show,
    initialError,
    isLoading,
    onSave,
    onCancel,
  }: {
    show: boolean;
    initialError: string | null;
    isLoading: boolean;
    onSave: (password: string) => void;
    onCancel: () => void;
  }) =>
    show ? (
      <div role="dialog" aria-busy={isLoading}>
        <p>{initialError}</p>
        <button onClick={() => onSave("a new password")}>save password</button>
        <button onClick={onCancel}>cancel password</button>
      </div>
    ) : null,
}));

vi.mock("@/components/overlay/CreateUserDialog", () => ({
  default: ({
    show,
    onCreate,
    onCancel,
  }: {
    show: boolean;
    onCreate: (name: string, password: string, role: string) => void;
    onCancel: () => void;
  }) =>
    show ? (
      <div role="dialog">
        <button onClick={() => onCreate("sam", "secret", "viewer")}>
          create user
        </button>
        <button onClick={onCancel}>cancel user</button>
      </div>
    ) : null,
}));

const click = (name: string) =>
  fireEvent.click(screen.getByRole("button", { name }));
const NEXT = "setupWizard.actions.next";
const SKIP = "setupWizard.actions.skip";
const BACK = "setupWizard.actions.back";

const savedConfig = () =>
  (http.put.mock.calls[0]?.[1] as { config_data: unknown }).config_data;

const steps = () => ({ onNext: vi.fn(), onBack: vi.fn(), onSkip: vi.fn() });

beforeEach(() => {
  server.replies = {};
  server.keys = [];
  plus.limit = undefined;
  http.put.mockResolvedValue({ status: 200 });
  http.post.mockResolvedValue({ status: 200 });
  localStorage.clear();
});

afterEach(() => {
  cleanup();
  vi.clearAllMocks();
  vi.useRealTimers();
  vi.unstubAllGlobals();
});

describe("SetupAccount", () => {
  const setup = (username?: string) => {
    const props = steps();
    const auth = {
      user: username ? { username, role: "admin" as const } : null,
      isLoading: false,
      isAuthenticated: Boolean(username),
      allowedCameras: [],
    };
    render(
      <AuthContext.Provider value={{ auth, login: vi.fn(), logout: vi.fn() }}>
        <SetupAccount {...props} />
      </AuthContext.Provider>,
    );
    return props;
  };

  it("secures the built-in admin when nobody is signed in", async () => {
    setup();
    click("setupWizard.account.changePassword");
    click("save password");

    expect(http.put).toHaveBeenCalledWith("users/admin/password", {
      password: "a new password",
    });
    await screen.findByText("setupWizard.account.passwordSet");
    expect(screen.queryByRole("dialog")).toBeNull();
  });

  it("changes the password of the signed in user", () => {
    setup("alex");
    click("setupWizard.account.changePassword");
    click("save password");

    expect(http.put.mock.calls[0]?.[0]).toBe("users/alex/password");
  });

  it("keeps the dialog open with the server's reason after a failure", async () => {
    http.put.mockRejectedValue({
      response: { data: { message: "Too short" } },
    });
    setup();
    click("setupWizard.account.changePassword");
    click("save password");

    await screen.findByText("Too short");
    expect(screen.queryByText("setupWizard.account.passwordSet")).toBeNull();

    // the old error is gone when the dialog opens again
    click("cancel password");
    click("setupWizard.account.changePassword");
    expect(screen.queryByText("Too short")).toBeNull();
  });

  it("lists the other users and adds one", async () => {
    server.replies["users"] = {
      data: [
        { username: "admin", role: "admin" },
        { username: "kim", role: "viewer" },
      ],
    };
    setup();
    expect(screen.getAllByText("admin")).toHaveLength(1);
    expect(screen.getByText("kim")).toBeTruthy();

    click("setupWizard.account.addUser");
    click("create user");

    expect(http.post).toHaveBeenCalledWith("users", {
      username: "sam",
      password: "secret",
      role: "viewer",
    });
    await waitFor(() => expect(server.mutate).toHaveBeenCalled());
    expect(screen.queryByRole("dialog")).toBeNull();
  });

  it("says why a user could not be added", async () => {
    http.post.mockRejectedValue({ response: { data: { detail: "Taken" } } });
    setup();
    click("setupWizard.account.addUser");
    click("create user");

    await waitFor(() => expect(toast.error).toHaveBeenCalledWith("Taken"));
    click("cancel user");
    expect(screen.queryByRole("dialog")).toBeNull();
  });

  it("says when the users could not be read", () => {
    server.replies["users"] = { error: new Error("offline") };
    setup();

    expect(screen.getByText("setupWizard.account.usersFailed")).toBeTruthy();
  });
});

describe("SetupCamera", () => {
  it("hands over every added camera with the codecs it knows", () => {
    const { onNext, onBack } = steps();
    render(<SetupCamera onNext={onNext} onBack={onBack} />);
    click("setupWizard.camera.addCamera");
    click("add porch");
    click("add porch");
    click("add yard");
    click("close dialog");

    expect(screen.queryByRole("dialog")).toBeNull();
    expect(screen.getAllByText("porch")).toHaveLength(1);
    click(NEXT);
    expect(onNext).toHaveBeenCalledWith(["porch", "yard"], { porch: "hevc" });
  });

  it("can be skipped without a camera", () => {
    const { onNext, onBack } = steps();
    render(<SetupCamera onNext={onNext} onBack={onBack} />);
    click(SKIP);

    expect(onNext).toHaveBeenCalledWith();
  });
});

describe("SetupDetector", () => {
  const CORAL: DetectionHardware = {
    key: "edgetpu",
    detector: "edgetpu",
    name: "Coral",
    units: [{ device: "edgetpu:usb:0", label: "USB" }],
    count: 2,
    unlimited: false,
  };
  const GPU: DetectionHardware = {
    key: "gpu",
    detector: "openvino",
    name: "Intel GPU",
    units: [{ device: "openvino:GPU", label: "GPU" }],
    count: 1,
    unlimited: true,
  };
  const ONNX: DetectionHardware = {
    key: "nvidia",
    detector: "onnx",
    name: "NVIDIA",
    units: [{ device: "onnx:0", label: "GPU" }],
    count: 1,
    unlimited: true,
  };

  const setup = (hardware: DetectionHardware[], cameraCount = 1) => {
    server.replies["hardware/probe"] = { data: hardware };
    const props = steps();
    render(<SetupDetector cameraCount={cameraCount} {...props} />);
    return props;
  };

  it("uses one process on hardware that only takes one", async () => {
    const { onNext } = setup([CORAL, GPU], 20);
    expect(screen.getByText("setupWizard.detector.recommended")).toBeTruthy();
    click(NEXT);

    await waitFor(() => expect(onNext).toHaveBeenCalledWith("edgetpu"));
    expect(savedConfig()).toEqual({
      models: [{ devices: ["edgetpu:usb:0"] }],
      detect: { enabled: true },
    });
  });

  it("runs more processes for more cameras on the picked hardware", async () => {
    const { onNext } = setup([CORAL, GPU], 20);
    fireEvent.click(screen.getByLabelText("Intel GPU"));
    click(NEXT);

    await waitFor(() => expect(onNext).toHaveBeenCalledWith("gpu"));
    expect(savedConfig()).toMatchObject({
      models: [{ devices: Array(3).fill("openvino:GPU") }],
    });
  });

  it("falls back to the CPU when the hardware could not be read", async () => {
    server.replies["hardware/probe"] = { error: new Error("offline") };
    const props = steps();
    render(<SetupDetector cameraCount={0} {...props} />);
    expect(screen.getByText("setupWizard.detector.probeFailed")).toBeTruthy();
    click(NEXT);

    await waitFor(() => expect(props.onNext).toHaveBeenCalledWith("cpu"));
  });

  it("waits while the hardware is read", () => {
    server.replies["hardware/probe"] = { isLoading: true };
    render(<SetupDetector cameraCount={0} {...steps()} />);

    expect(screen.getByText("setupWizard.detector.detecting")).toBeTruthy();
    expect(screen.queryByRole("button")).toBeNull();
  });

  it("writes nothing for hardware that still needs a model", () => {
    const { onNext, onSkip } = setup([ONNX]);
    expect(
      screen.getByText("readTheDocumentation").getAttribute("href"),
    ).toContain("object_detectors");
    click("setupWizard.detector.continueWithout");

    expect(onSkip).toHaveBeenCalledWith("nvidia");
    expect(onNext).not.toHaveBeenCalled();
    expect(http.put).not.toHaveBeenCalled();
  });

  it("offers the Frigate+ models that run on the hardware", async () => {
    server.replies["config"] = { data: { plus: { enabled: true } } };
    const model = { width: 640, height: 640 };
    server.replies["/plus/models"] = {
      data: [
        { ...model, id: "a", name: "Mine", supportedDetectors: ["onnx"] },
        { ...model, id: "b", name: "Other", supportedDetectors: ["edgetpu"] },
      ],
    };
    const { onNext } = setup([ONNX]);
    expect(screen.queryByText("Other (640x640)")).toBeNull();
    fireEvent.change(screen.getByLabelText("plus model"), {
      target: { value: "a" },
    });
    click(NEXT);

    await waitFor(() => expect(onNext).toHaveBeenCalledWith("nvidia"));
    expect(savedConfig()).toMatchObject({
      models: [{ devices: ["onnx:0"], path: "plus://a" }],
    });
  });

  it("shows how long Frigate+ asked to wait", () => {
    server.replies["config"] = { data: { plus: { enabled: true } } };
    plus.limit = "Try again in 1 hour";
    setup([ONNX]);

    expect(screen.getByText("Try again in 1 hour")).toBeTruthy();
  });

  it("stays on the step when saving fails", async () => {
    http.put.mockRejectedValue(new Error("offline"));
    const { onNext } = setup([CORAL]);
    click(NEXT);

    await waitFor(() =>
      expect(toast.error).toHaveBeenCalledWith("setupWizard.errors.saveFailed"),
    );
    expect(onNext).not.toHaveBeenCalled();
    await screen.findByRole("button", { name: NEXT });
  });
});

describe("SetupHwAccel", () => {
  const VAAPI: HwaccelFamily = {
    key: "vaapi",
    presets: { any: "preset-vaapi" },
  };
  const QSV: HwaccelFamily = {
    key: "qsv",
    presets: { h264: "preset-intel-qsv-h264", h265: "preset-intel-qsv-h265" },
  };

  const setup = (
    codecs: Record<string, string>,
    data?: { recommended: string; available: HwaccelFamily[] },
    detector?: string,
  ) => {
    const reply = { data };
    server.replies = new Proxy({} as Record<string, Reply>, {
      get: (_target, key) =>
        String(key).startsWith("hardware/hwaccel") ? reply : undefined,
    });
    const props = steps();
    render(
      <SetupHwAccel
        {...(detector && { detectorHardwareKey: detector })}
        detectCodecs={codecs}
        {...props}
      />,
    );
    return props;
  };

  it("asks for the detector and the codecs in use", () => {
    setup(
      { porch: "hevc", yard: "H264", door: "h264" },
      { recommended: "", available: [] },
      "gpu",
    );

    expect(server.keys[0]).toBe(
      "hardware/hwaccel?detector=gpu&codecs=h265%2Ch264",
    );
  });

  it("saves the recommended preset for every codec", async () => {
    const { onNext } = setup(
      {},
      { recommended: "vaapi", available: [VAAPI, QSV] },
    );
    expect(server.keys[0]).toBe("hardware/hwaccel");
    click(NEXT);

    await waitFor(() => expect(onNext).toHaveBeenCalledWith(true));
    expect(savedConfig()).toEqual({ ffmpeg: { hwaccel_args: "preset-vaapi" } });
  });

  it("saves one preset when every camera shares it", async () => {
    const { onNext } = setup(
      { porch: "hevc", yard: "h265" },
      { recommended: "", available: [VAAPI, QSV] },
    );
    fireEvent.click(screen.getByLabelText("setupWizard.hwaccel.families.qsv"));
    click(NEXT);

    await waitFor(() => expect(onNext).toHaveBeenCalledWith(true));
    expect(savedConfig()).toEqual({
      ffmpeg: { hwaccel_args: "preset-intel-qsv-h265" },
    });
  });

  it("saves per camera when the codecs differ, leaving out unknown ones", async () => {
    const { onNext } = setup(
      { porch: "hevc", yard: "h264", door: "mjpeg" },
      { recommended: "qsv", available: [QSV] },
    );
    click(NEXT);

    await waitFor(() => expect(onNext).toHaveBeenCalledWith(true));
    expect(savedConfig()).toEqual({
      cameras: {
        porch: { ffmpeg: { hwaccel_args: "preset-intel-qsv-h265" } },
        yard: { ffmpeg: { hwaccel_args: "preset-intel-qsv-h264" } },
      },
    });
  });

  it("uses the family's first preset without a known codec", async () => {
    setup({}, { recommended: "qsv", available: [QSV] });
    click(NEXT);

    await waitFor(() => expect(http.put).toHaveBeenCalled());
    expect(savedConfig()).toEqual({
      ffmpeg: { hwaccel_args: "preset-intel-qsv-h264" },
    });
  });

  it("writes an empty list to turn it off", async () => {
    setup({}, { recommended: "vaapi", available: [VAAPI] });
    fireEvent.click(screen.getByLabelText("setupWizard.hwaccel.families.none"));
    click(NEXT);

    await waitFor(() => expect(http.put).toHaveBeenCalled());
    expect(savedConfig()).toEqual({ ffmpeg: { hwaccel_args: [] } });
  });

  it("leaves the default in place when nothing was found", () => {
    const { onNext } = setup({}, { recommended: "", available: [] });
    click(NEXT);

    expect(onNext).toHaveBeenCalledWith(false);
    expect(http.put).not.toHaveBeenCalled();
  });

  it("stays on the step when saving fails", async () => {
    http.put.mockRejectedValue(new Error("offline"));
    const { onNext } = setup({}, { recommended: "vaapi", available: [VAAPI] });
    click(NEXT);

    await waitFor(() => expect(toast.error).toHaveBeenCalled());
    expect(onNext).not.toHaveBeenCalled();
  });

  it("waits while the hardware is read", () => {
    server.replies["hardware/hwaccel"] = { isLoading: true };
    render(<SetupHwAccel detectCodecs={{}} {...steps()} />);

    expect(screen.getByText("setupWizard.hwaccel.detecting")).toBeTruthy();
  });
});

describe("SetupRecording", () => {
  const setup = (cameraNames = ["porch"]) => {
    server.replies["stats"] = {
      data: {
        service: {
          storage: { "/tmp/frigate/recordings": { free: 1024 * 1000 } },
        },
      },
    };
    const props = steps();
    render(<SetupRecording cameraNames={cameraNames} {...props} />);
    return props;
  };

  it("keeps events only by default", async () => {
    const { onNext } = setup();
    click(NEXT);

    await waitFor(() => expect(onNext).toHaveBeenCalled());
    expect(savedConfig()).toEqual({
      record: {
        enabled: true,
        alerts: { retain: { days: 10 } },
        detections: { retain: { days: 10 } },
        continuous: { days: 0 },
      },
    });
  });

  it("records around the clock and estimates what fits", async () => {
    setup();
    fireEvent.click(
      screen.getByLabelText("setupWizard.recording.modes.continuous.label"),
    );
    // 1000 GB at about 21 GB a day
    expect(
      screen.getByText(/storageEstimate.*"free":1000,"days":47,"cameras":1/),
    ).toBeTruthy();
    fireEvent.change(
      screen.getByLabelText("setupWizard.recording.retentionDays"),
      { target: { value: "9999" } },
    );
    click(NEXT);

    await waitFor(() => expect(http.put).toHaveBeenCalled());
    expect(savedConfig()).toMatchObject({
      record: { continuous: { days: 365 }, alerts: { retain: { days: 365 } } },
    });
  });

  it("writes only the switch when recording is off", async () => {
    setup([]);
    expect(screen.getByText("setupWizard.recording.noCameras")).toBeTruthy();
    fireEvent.click(screen.getByRole("switch"));
    click(NEXT);

    await waitFor(() => expect(http.put).toHaveBeenCalled());
    expect(savedConfig()).toEqual({ record: { enabled: false } });
  });

  it("stays on the step when saving fails", async () => {
    http.put.mockRejectedValue(new Error("offline"));
    const { onNext } = setup();
    click(NEXT);

    await waitFor(() => expect(toast.error).toHaveBeenCalled());
    expect(onNext).not.toHaveBeenCalled();
  });
});

describe("SetupComplete", () => {
  const setup = (restartRequired: boolean, cameraNames: string[] = []) => {
    vi.stubGlobal("location", { href: "/setup" });
    const onBack = vi.fn();
    render(
      <SetupComplete
        cameraNames={cameraNames}
        configuredSteps={{
          camera: cameraNames.length > 0,
          hwaccel: true,
          detector: false,
          recording: true,
        }}
        restartRequired={restartRequired}
        onBack={onBack}
      />,
    );
    return onBack;
  };

  const poll = (times: number) =>
    act(() => vi.advanceTimersByTimeAsync(2000 * times));

  it("lists what was set up and opens the live view without a restart", () => {
    setup(false, ["porch", "yard"]);
    expect(screen.getByText("porch")).toBeTruthy();
    expect(screen.getByText("yard")).toBeTruthy();
    expect(screen.getAllByText("setupWizard.complete.configured")).toHaveLength(
      2,
    );
    expect(
      screen.getAllByText("setupWizard.complete.notConfigured"),
    ).toHaveLength(1);
    click("setupWizard.complete.goToLiveView");

    expect(window.location.href).toBe("/");
    expect(http.post).not.toHaveBeenCalled();
    expect(isSetupDismissed()).toBe(true);
  });

  it("waits for the server to go away and come back", async () => {
    vi.useFakeTimers();
    http.get
      .mockResolvedValueOnce({ status: 200 })
      .mockRejectedValueOnce(new Error("down"))
      .mockResolvedValue({ status: 200 });
    setup(true);
    click("setupWizard.complete.applyAndRestart");
    await poll(1);
    expect(http.post).toHaveBeenCalledWith("restart");
    expect(screen.getByText("setupWizard.complete.restarting")).toBeTruthy();

    // the old process answering is not the restart being done
    expect(window.location.href).toBe("/setup");
    await poll(1);
    expect(window.location.href).toBe("/setup");
    await poll(1);
    expect(window.location.href).toBe("/");

    await poll(3);
    expect(http.get).toHaveBeenCalledTimes(3);
  });

  it("opens the live view after two minutes without an answer", async () => {
    vi.useFakeTimers();
    http.get.mockRejectedValue(new Error("down"));
    setup(true);
    click("setupWizard.complete.applyAndRestart");
    await poll(60);
    expect(window.location.href).toBe("/setup");
    await poll(1);

    expect(window.location.href).toBe("/");
  });

  it("returns to the summary when the restart is refused", async () => {
    http.post.mockRejectedValue(new Error("refused"));
    setup(true);
    click("setupWizard.complete.applyAndRestart");

    await waitFor(() => expect(toast.error).toHaveBeenCalled());
    const finish = await screen.findByRole("button", {
      name: "setupWizard.complete.applyAndRestart",
    });
    expect((finish as HTMLButtonElement).disabled).toBe(false);
  });

  it("goes back", () => {
    const onBack = setup(false);
    click(BACK);

    expect(onBack).toHaveBeenCalled();
  });
});
