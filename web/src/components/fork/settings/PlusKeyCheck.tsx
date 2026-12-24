/**
 * Fork: asks Frigate+ whether the configured API key works (UI173).
 *
 * Upstream #24918 puts this in FrigatePlusSettingsView. It sits next to this
 * fork's own key status here, so the view needs only one line.
 */

import { useState } from "react";
import axios from "axios";
import { useTranslation } from "react-i18next";
import { LuCircleCheck, LuCircleX, LuTriangleAlert } from "react-icons/lu";
import ActivityIndicator from "@/components/indicators/activity-indicator";
import { Button } from "@/components/ui/button";
import { useIsAdmin } from "@/hooks/use-is-admin";

type KeyStatus = "valid" | "invalid" | "unreachable" | "not_set";

const RESULTS = {
  valid: {
    icon: <LuCircleCheck className="size-5 shrink-0 text-success" />,
    label: "frigatePlus.apiKey.serverValid",
  },
  invalid: {
    icon: <LuCircleX className="size-5 shrink-0 text-danger" />,
    label: "frigatePlus.apiKey.serverInvalid",
  },
  unreachable: {
    icon: <LuTriangleAlert className="size-5 shrink-0 text-yellow-500" />,
    label: "frigatePlus.apiKey.serverUnreachable",
  },
} as const;

export default function PlusKeyCheck() {
  const { t } = useTranslation(["views/settings"]);
  const isAdmin = useIsAdmin();
  const [checking, setChecking] = useState(false);
  const [status, setStatus] = useState<KeyStatus>();

  if (!isAdmin) {
    return null;
  }

  const check = async () => {
    setChecking(true);

    try {
      const { data } = await axios.post<{ status: KeyStatus }>("plus/validate");
      setStatus(data.status);
    } catch {
      setStatus("unreachable");
    } finally {
      setChecking(false);
    }
  };

  const result = status && RESULTS[status === "not_set" ? "invalid" : status];

  return (
    <div className="mt-3 flex flex-col items-start gap-2">
      <Button
        size="sm"
        variant="outline"
        disabled={checking}
        onClick={() => void check()}
      >
        {checking && <ActivityIndicator className="mr-2" size={16} />}
        {checking
          ? t("frigatePlus.apiKey.validating")
          : t("frigatePlus.apiKey.validate")}
      </Button>
      <div role="status">
        {result && !checking && (
          <div className="flex items-center gap-2 text-sm">
            {result.icon}
            {t(result.label)}
          </div>
        )}
      </div>
    </div>
  );
}
