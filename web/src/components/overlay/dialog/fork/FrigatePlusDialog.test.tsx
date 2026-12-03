import "@testing-library/jest-dom/vitest";
import { cleanup, fireEvent, render, screen } from "@testing-library/react";
import axios, { AxiosError, AxiosHeaders } from "axios";
import { afterEach, expect, it, vi } from "vitest";
import type { ReactNode } from "react";
import type { Event } from "@/types/event";
import { FrigatePlusDialog } from "../FrigatePlusDialog";

// B57 (upstream #25075): a submission Frigate+ refuses for its rate limit
// says how long to wait, and the question stays available to retry

const toast = vi.hoisted(() => ({ error: vi.fn() }));

vi.mock("sonner", () => ({ toast }));
vi.mock("react-i18next", () => ({
  useTranslation: () => ({
    i18n: { language: "en" },
    t: (key: string, options?: { duration?: string }) =>
      options?.duration ? `${key} ${options.duration}` : key,
  }),
  Trans: ({ children }: { children: ReactNode }) => children,
}));
vi.mock("react-zoom-pan-pinch", () => ({
  TransformWrapper: ({ children }: { children: ReactNode }) => children,
  TransformComponent: ({ children }: { children: ReactNode }) => children,
}));
vi.mock("@/utils/i18n", () => ({
  getTranslatedLabel: (label: string) => label,
}));
vi.mock("@/hooks/use-is-admin", () => ({ useIsAdmin: () => true }));
vi.mock("@/hooks/use-date-locale", () => ({ useDateLocale: () => undefined }));

const asEvent = (value: unknown) => value as Event;

const upload = asEvent({
  id: "front-1",
  label: "person",
  end_time: 100,
  data: { type: "object" },
});

function mount() {
  const onEventUploaded = vi.fn();
  render(
    <FrigatePlusDialog
      upload={upload}
      onClose={vi.fn()}
      onEventUploaded={onEventUploaded}
    />,
  );
  fireEvent.click(screen.getByRole("button", { name: "button.yes" }));
  return onEventUploaded;
}

afterEach(() => {
  cleanup();
  vi.restoreAllMocks();
  toast.error.mockReset();
});

it("submits the event and shows it as submitted", async () => {
  const post = vi
    .spyOn(axios, "post")
    .mockResolvedValue({ status: 200, data: { success: true } });

  const onEventUploaded = mount();

  expect(
    await screen.findByText("explore.plus.review.state.submitted"),
  ).toBeInTheDocument();
  expect(post).toHaveBeenCalledWith("events/front-1/plus", {
    include_annotation: 1,
  });
  expect(onEventUploaded).toHaveBeenCalledOnce();
  expect(toast.error).not.toHaveBeenCalled();
});

it("says how long to wait when Frigate+ rate limits the submission", async () => {
  const config = { headers: new AxiosHeaders() };
  vi.spyOn(axios, "post").mockRejectedValue(
    new AxiosError("limited", "ERR_BAD_REQUEST", config, null, {
      status: 429,
      statusText: "",
      headers: {},
      config,
      data: { retry_after: 120 },
    }),
  );

  const onEventUploaded = mount();

  expect(
    await screen.findByRole("button", { name: "button.yes" }),
  ).toBeInTheDocument();
  expect(toast.error).toHaveBeenCalledWith(
    "plusRateLimited.retryIn 2 minutes",
    { position: "top-center" },
  );
  expect(onEventUploaded).not.toHaveBeenCalled();
});

it("reports an unsuccessful submission with the generic error", async () => {
  vi.spyOn(axios, "post").mockResolvedValue({
    status: 200,
    data: { success: false },
  });

  mount();

  expect(
    await screen.findByRole("button", { name: "button.yes" }),
  ).toBeInTheDocument();
  expect(toast.error).toHaveBeenCalledWith("explore.plus.review.toast.error", {
    position: "top-center",
  });
});
