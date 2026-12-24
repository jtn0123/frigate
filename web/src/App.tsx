import PageLoading from "@/components/navigation/PageLoading";
import Providers from "@/context/providers";
import {
  createBrowserRouter,
  RouterProvider,
  Routes,
  Route,
  useLocation,
} from "react-router-dom";
import Wrapper from "@/components/Wrapper";
import Sidebar from "@/components/navigation/Sidebar";

import { isIOS } from "react-device-detect";
import { useIsMobile } from "@/hooks/fork/use-viewport";
import Statusbar from "./components/Statusbar";
import Bottombar from "./components/navigation/Bottombar";
import { lazy, useContext, useEffect, useState } from "react";
import { Redirect } from "./components/navigation/Redirect";
import { cn } from "./lib/utils";
import { isPWA } from "./utils/isPWA";
import ProtectedRoute from "@/components/auth/ProtectedRoute";
import useSWR from "swr";
import { FrigateConfig } from "./types/frigateConfig";
import ActivityIndicator from "@/components/indicators/activity-indicator";
import { isRedirectingToLogin } from "@/api/auth-redirect";
import RouteErrorBoundary, {
  RouteSuspense,
} from "@/components/fork/RouteErrorBoundary";
import CommandPaletteGate from "@/components/fork/CommandPaletteGate";
import { isPublicSharePath } from "@/lib/fork/share-path";
import { isKioskPath } from "@/lib/fork/kiosk";
import { isForkEnabled } from "@/fork/flags";
import { mobilePageRootClass, phoneShell } from "@/lib/fork/phone-shell";
import { AuthContext } from "@/context/auth-state";
import { useIsAdmin } from "@/hooks/use-is-admin";
import { isSetupDismissed } from "@/utils/setupWizard";
import { allowAndroidPageZoom } from "@/lib/fork/viewport-zoom";

allowAndroidPageZoom();

const Live = lazy(() => import("@/pages/Live"));
const Events = lazy(() => import("@/pages/Events"));
const Explore = lazy(() => import("@/pages/Explore"));
const Exports = lazy(() => import("@/pages/Exports"));
const ConfigEditor = lazy(() => import("@/pages/ConfigEditor"));
const System = lazy(() => import("@/pages/System"));
const Settings = lazy(() => import("@/pages/Settings"));
const UIPlayground = import.meta.env.DEV
  ? lazy(() => import("@/pages/UIPlayground"))
  : undefined;
const FaceLibrary = lazy(() => import("@/pages/FaceLibrary"));
const Classification = lazy(() => import("@/pages/ClassificationModel"));
const Chat = lazy(() => import("@/pages/Chat"));
const Logs = lazy(() => import("@/pages/Logs"));
const AccessDenied = lazy(() => import("@/pages/AccessDenied"));
const Replay = lazy(() => import("@/pages/Replay"));
const ShareClipPage = lazy(() => import("@/pages/fork/ShareClipPage"));
const SuggestionReportPage = lazy(
  () => import("@/pages/fork/SuggestionReportPage"),
);
const KioskPage = lazy(() => import("@/pages/fork/KioskPage"));
const SpotlightsPage = lazy(() => import("@/pages/fork/SpotlightsPage"));
const SetupWizard = lazy(() => import("@/pages/SetupWizard"));

function App() {
  return (
    <Providers>
      <RouterProvider router={router} />
    </Providers>
  );
}

function AppLayout() {
  const { data: config } = useSWR<FrigateConfig>("config", {
    revalidateOnFocus: false,
  });
  return (
    <Wrapper>
      {config?.safe_mode ? <SafeAppView /> : <DefaultAppView config={config} />}
    </Wrapper>
  );
}

function DefaultAppView({
  config,
}: Readonly<{ config: FrigateConfig | undefined }>) {
  const isMobile = useIsMobile();
  const isDesktop = !isMobile;
  const location = useLocation();
  const publicShare = isPublicSharePath(location.pathname);

  // decided once per load: adding the first camera part way through the
  // wizard must not pull the wizard out from under the user
  const [showWizard, setShowWizard] = useState<boolean>();
  const { auth } = useContext(AuthContext);
  const isAdmin = useIsAdmin();

  useEffect(() => {
    // every step writes through admin only endpoints, and the role isn't
    // known until the profile resolves
    if (config && !auth.isLoading && showWizard === undefined) {
      setShowWizard(
        isAdmin &&
          Object.keys(config.cameras ?? {}).length === 0 &&
          !isSetupDismissed(),
      );
    }
  }, [config, auth.isLoading, isAdmin, showWizard]);

  if (publicShare) {
    return (
      <div className="size-full overflow-hidden">
        <RouteSuspense fallback={<PageLoading />}>
          <Routes>
            <Route path="/share/:token" element={<ShareClipPage />} />
          </Routes>
        </RouteSuspense>
      </div>
    );
  }

  // Compute required roles for main routes, ensuring we have config first
  // to prevent race condition where custom roles are temporarily unavailable
  const mainRouteRoles = config?.auth?.roles
    ? Object.keys(config.auth.roles)
    : undefined;

  // Show loading indicator during redirect to prevent React from attempting to render
  // lazy components, which would cause error #426 (suspension during synchronous navigation)
  if (isRedirectingToLogin()) {
    return (
      <div className="size-full overflow-hidden">
        <ActivityIndicator className="absolute left-1/2 top-1/2 -translate-x-1/2 -translate-y-1/2" />
      </div>
    );
  }

  // fork (UI19): the wall display is signed in but has no app chrome
  if (isForkEnabled("kioskMode") && isKioskPath(location.pathname)) {
    return (
      <div id="pageRoot" className="absolute inset-0 overflow-hidden">
        <RouteSuspense fallback={<PageLoading />}>
          <Routes>
            <Route element={<ProtectedRoute requiredRoles={mainRouteRoles} />}>
              <Route path="/kiosk" element={<KioskPage />} />
            </Route>
          </Routes>
        </RouteSuspense>
      </div>
    );
  }

  // Show setup wizard for first-time users
  if (showWizard) {
    return (
      // scrolls: a step can be taller than a phone screen
      <div className="size-full overflow-y-auto">
        <RouteSuspense fallback={<PageLoading />}>
          <SetupWizard />
        </RouteSuspense>
      </div>
    );
  }

  return (
    <div className="size-full overflow-hidden">
      {/* fork (C1, UI156): one boundary per piece, as upstream #24255 does */}
      <RouteErrorBoundary variant="chrome">
        {isDesktop && <Sidebar />}
      </RouteErrorBoundary>
      <RouteErrorBoundary variant="chrome">
        {isDesktop && <Statusbar />}
      </RouteErrorBoundary>
      <RouteErrorBoundary variant="chrome">
        {isMobile && <Bottombar />}
      </RouteErrorBoundary>
      <RouteErrorBoundary variant="chrome">
        <CommandPaletteGate />
      </RouteErrorBoundary>
      {isIOS && isPWA && (
        // iOS 26+ blurs the top of a Home Screen web app unless an opaque,
        // fixed, full-width box sits under the status bar
        <div className="pointer-events-none fixed inset-x-0 top-0 z-50 h-2 bg-background landscape:hidden" />
      )}
      <div
        id="pageRoot"
        className={cn(
          "absolute right-0 top-0 overflow-hidden",
          // fork: phoneShell reserves insets in a tab and stays compact in landscape
          isMobile
            ? mobilePageRootClass(phoneShell, Boolean(isPWA))
            : "bottom-8 left-[52px]",
        )}
      >
        <RouteSuspense fallback={<PageLoading />}>
          <Routes>
            <Route element={<ProtectedRoute requiredRoles={mainRouteRoles} />}>
              <Route index element={<Live />} />
              <Route path="/review" element={<Events />} />
              {/* fork (UI144): the ranked feed of the activity worth a look */}
              {isForkEnabled("spotlights") && (
                <Route path="/spotlights" element={<SpotlightsPage />} />
              )}
              <Route path="/explore" element={<Explore />} />
              <Route path="/export" element={<Exports />} />
              <Route path="/settings" element={<Settings />} />
            </Route>
            <Route element={<ProtectedRoute requiredRoles={["admin"]} />}>
              <Route path="/system" element={<System />} />
              <Route path="/config" element={<ConfigEditor />} />
              <Route path="/logs" element={<Logs />} />
              <Route path="/faces" element={<FaceLibrary />} />
              <Route path="/classification" element={<Classification />} />
              {/* fork (I47): the suggestion report of one custom model */}
              <Route
                path="/classification/suggestions/:model"
                element={<SuggestionReportPage />}
              />
              <Route path="/chat" element={<Chat />} />
              {UIPlayground && (
                <Route path="/playground" element={<UIPlayground />} />
              )}
              <Route path="/replay" element={<Replay />} />
            </Route>
            <Route path="/share/:token" element={<ShareClipPage />} />
            <Route path="/unauthorized" element={<AccessDenied />} />
            <Route path="*" element={<Redirect to="/" />} />
          </Routes>
        </RouteSuspense>
      </div>
    </div>
  );
}

function SafeAppView() {
  return (
    <div className="size-full overflow-hidden">
      <div
        id="pageRoot"
        className={cn("absolute bottom-0 left-0 right-0 top-0 overflow-hidden")}
      >
        <RouteSuspense>
          <ConfigEditor />
        </RouteSuspense>
      </div>
    </div>
  );
}

const router = createBrowserRouter([{ path: "*", element: <AppLayout /> }], {
  basename: window.baseUrl,
});

export default App;
