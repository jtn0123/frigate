import "@testing-library/jest-dom/vitest";
import { cleanup, render, screen } from "@testing-library/react";
import axios, { AxiosError, AxiosHeaders } from "axios";
import { afterEach, expect, it, vi } from "vitest";
import { ModelSourcePicker } from "../ModelSourcePicker";

// B57 (upstream #25075): the Frigate+ model list is keyed by model ID, and a
// rate-limited request says how long to wait instead of "no models"

type Fetcher = (url: string) => Promise<unknown>;

const swr = vi.hoisted(() => ({
  fetcher: undefined as Fetcher | undefined,
  error: undefined as unknown,
}));

vi.mock("swr", () => ({
  default: (key: string | null, options?: { fetcher?: Fetcher }) => {
    if (key === "config") {
      return { data: { plus: { enabled: true } } };
    }
    if (key === "/plus/models") {
      swr.fetcher = options?.fetcher;
      return { data: undefined, error: swr.error, isLoading: false };
    }
    return { data: undefined };
  },
}));
vi.mock("react-i18next", () => ({
  useTranslation: () => ({
    i18n: { language: "en" },
    t: (key: string, options?: { duration?: string }) =>
      options?.duration ? `${key} ${options.duration}` : key,
  }),
  Trans: ({ children }: { children: string }) => children,
}));
vi.mock("@/hooks/use-date-locale", () => ({ useDateLocale: () => undefined }));

function mount() {
  render(
    <ModelSourcePicker
      path="plus://abc"
      onPathChange={vi.fn()}
      customFields={null}
    />,
  );
}

afterEach(() => {
  cleanup();
  vi.restoreAllMocks();
  swr.fetcher = undefined;
  swr.error = undefined;
});

it("keys the fetched Frigate+ models by ID", async () => {
  const models = [
    { id: "abc", name: "yolo" },
    { id: "def", name: "mobiledet" },
  ];
  const get = vi.spyOn(axios, "get").mockResolvedValue({ data: models });

  mount();

  expect(swr.fetcher).toBeDefined();
  await expect(swr.fetcher?.("/plus/models")).resolves.toEqual({
    abc: models[0],
    def: models[1],
  });
  expect(get).toHaveBeenCalledWith("/plus/models", { withCredentials: true });
});

it("shows how long to wait when Frigate+ rate limits the model list", () => {
  const config = { headers: new AxiosHeaders() };
  swr.error = new AxiosError("limited", "ERR_BAD_REQUEST", config, null, {
    status: 429,
    statusText: "",
    headers: {},
    config,
    data: { retry_after: 60 },
  });

  mount();

  expect(
    screen.getByText("plusRateLimited.retryIn 1 minute"),
  ).toBeInTheDocument();
});

it("shows no wait message for other failures", () => {
  swr.error = new Error("offline");

  mount();

  expect(screen.queryByText(/plusRateLimited/)).not.toBeInTheDocument();
});
