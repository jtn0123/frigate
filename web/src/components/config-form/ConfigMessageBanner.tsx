import { useTranslation } from "react-i18next";
import { Link } from "react-router-dom";
import { Alert, AlertDescription } from "@/components/ui/alert";
import { LuInfo, LuTriangleAlert, LuCircleAlert } from "react-icons/lu";
import type {
  ConditionalMessage,
  MessageSeverity,
} from "./section-configs/types";

const severityVariantMap: Record<
  MessageSeverity,
  "info" | "warning" | "destructive"
> = {
  info: "info",
  warning: "warning",
  error: "destructive",
};

function SeverityIcon({ severity }: Readonly<{ severity: MessageSeverity }>) {
  switch (severity) {
    case "info":
      return <LuInfo className="size-4 shrink-0" />;
    case "warning":
      return <LuTriangleAlert className="size-4 shrink-0" />;
    case "error":
      return <LuCircleAlert className="size-4 shrink-0" />;
  }
}

type ConfigMessageBannerProps = {
  messages: ConditionalMessage[];
};

export function ConfigMessageBanner({
  messages,
}: Readonly<ConfigMessageBannerProps>) {
  const { t } = useTranslation("views/settings");

  if (messages.length === 0) return null;

  return (
    <div className="max-w-5xl space-y-2">
      {messages.map((msg) => (
        <Alert
          key={msg.key}
          variant={severityVariantMap[msg.severity]}
          className="flex items-center [&>svg+div]:translate-y-0 [&>svg]:static [&>svg~*]:pl-2"
        >
          <SeverityIcon severity={msg.severity} />
          <AlertDescription className="flex flex-wrap items-center gap-x-3 gap-y-1">
            <span>{t(msg.messageKey, msg.values ?? {})}</span>
            {/* fork (UI117): a message can offer the settings that fix it */}
            {msg.resolvedAction && (
              <Link
                to={msg.resolvedAction.href}
                className="shrink-0 font-medium underline underline-offset-4"
              >
                {t(msg.resolvedAction.labelKey)}
              </Link>
            )}
          </AlertDescription>
        </Alert>
      ))}
    </div>
  );
}
