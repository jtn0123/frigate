import { baseUrl } from "@/api/baseUrl";

export const NOTIFICATION_SERVICE_WORKER = `${baseUrl}notifications-worker.js`;

// A worker on a parent path can match this URL. Settings and session linking
// must only use the registration for this Frigate installation.
export async function getNotificationRegistration() {
  const worker = await navigator.serviceWorker.getRegistration(
    NOTIFICATION_SERVICE_WORKER,
  );
  return worker?.scope === baseUrl ? worker : undefined;
}
