import { readFileSync } from "node:fs";
import { URL as NodeURL } from "node:url";
import { runInNewContext } from "node:vm";
import { expect, it, vi } from "vitest";

// The browser loads this classic worker directly from public/.
const source = readFileSync(
  new NodeURL("../../../public/notifications-worker.js", import.meta.url),
  "utf8",
);

it.each(["https://example.test/", "https://example.test/ingress/frigate/"])(
  "keeps push assets, links and review actions under %s",
  (scope) => {
    const listeners = new Map<string, (event: unknown) => void>();
    const openWindow = vi.fn();
    const fetch = vi.fn();
    const showNotification =
      vi.fn<(title: string, options: NotificationOptions) => void>();
    runInNewContext(source, {
      URL,
      fetch,
      navigator: { userAgent: "test" },
      clients: { openWindow },
      self: {
        addEventListener: listeners.set.bind(listeners),
        registration: { scope, showNotification },
      },
    });

    const waitUntil = vi.fn();
    const push = (direct_url: string, image?: string) =>
      listeners.get("push")?.({
        data: { json: () => ({ type: "alert", id: "42", direct_url, image }) },
        waitUntil,
      });
    push("/review?id=42", "/clips/review/42.webp");
    const options = showNotification.mock.calls[0]?.[1];
    expect(options).toMatchObject({
      icon: `${scope}images/maskable-icon.png`,
      image: `${scope}clips/review/42.webp`,
      badge: `${scope}images/maskable-badge.png`,
      data: { id: "42", link: `${scope}review?id=42` },
    });

    const notification = { data: options?.data as unknown, close: vi.fn() };
    const click = listeners.get("notificationclick");
    click?.({ notification, waitUntil });
    expect(openWindow).toHaveBeenCalledWith(`${scope}review?id=42`);
    click?.({ notification, waitUntil, action: "markReviewed" });
    expect(fetch).toHaveBeenCalledWith(
      `${scope}api/reviews/viewed`,
      expect.objectContaining({
        method: "POST",
        body: JSON.stringify({ ids: ["42"] }),
      }),
    );

    push("/explore?event_id=42", "api/events/42/thumbnail.webp");
    expect(showNotification.mock.calls[1]?.[1]).toMatchObject({
      image: `${scope}api/events/42/thumbnail.webp`,
      data: { link: `${scope}explore?event_id=42` },
    });
    push("/#front");
    expect(showNotification.mock.calls[2]?.[1]).toMatchObject({
      image: undefined,
      data: { link: `${scope}#front` },
    });
  },
);
