# Frigate Viewer (Android)

A native Android client for a [Frigate NVR](https://frigate.video) server, built with
Kotlin and Jetpack Compose.
Tested server range: Frigate 0.18.x (fork base 0.18.3).

## Using the viewer

- **Review** opens the last 24 hours. Choose a day, camera, or severity to narrow the list.
  Hold an event for a quick preview. Open it to play the recording, step through events,
  or see the footage before and after. Search supports descriptions when enabled on your server.
- **Cameras** shows the latest pictures and activity. Open a camera for live video (with
  Picture-in-Picture when you leave the app during live playback), open **Live grid** to
  watch several cameras at once, or open its recording timeline. Choose a recorded day and
  move along the strip to find a moment (seamless crossing between recording windows relies
  on a server with `#364`).
- **Save clip** on an event or timeline lets you adjust the start and end before saving.
  In **Settings > Saved clips**, play a finished clip from the server, download it, or share it.
- **Health** in Settings shows server, detector, CPU/GPU, storage, and per-camera status.
- **Camera alerts** are off until you turn on individual cameras in Settings. You can
  limit alerts to specific objects. A home-screen widget can show one camera and the
  number of alerts left to review across all cameras. Long-press the launcher icon for
  **launcher shortcuts** straight to Review, Search, or a camera.
- **Require unlock** in Settings locks the viewer behind biometrics or the device screen
  lock after 30 seconds away, pauses live video and feeds while locked, keeps the app out
  of screenshots and Recents, and hides widget pictures.

## Install or update on your phone

For an update, use the owner's release APK signed with the same key as the installed
app. Open that APK on the phone and choose **Update** to keep your settings. Check
**Settings > About > App version** for the version and build number.

### In-app updates from GitHub releases

Release builds (`com.jtn.frigateviewer`) check public GitHub releases on
`jtn0123/frigate` for non-draft, non-prerelease `android-v*` releases carrying a
`release.json` manifest:

- **One-time manual install**: the first release that includes the built-in updater
  (version 0.10.0) must be installed manually once (by opening the release APK signed
  with the pinned update key on the phone or installing over `adb`). After that, later
  releases signed with the same pinned key can be downloaded and installed from inside
  the app.
- **Quiet daily check**: at most once every 24 hours when the app comes to the
  foreground, using a separate system-trust HTTP client with no Frigate cookies, auth
  headers, custom certificates, or WireGuard tunnel routing. Automatic check errors fail
  quietly, and no notifications are sent. After a transient failure or an interrupted
  check, the next automatic attempt can run after six hours. A GitHub rate limit
  keeps the daily schedule.
- **Settings UI**: when a newer compatible release (`versionCode` higher than installed
  and `minSdk` supported by the device) is found, a small dot appears on the **Settings**
  tab and **Settings > About > Updates** shows **Update available** with plain-text
  release notes and a manual **Check now** button. Manual checks reuse the last
  result for 15 minutes, or an hour after GitHub limits requests. Locking the
  app or restarting it preserves the cooldown.
- **Verification before install**: tapping the update downloads the APK to app-private
  cache (`cacheDir/updates/`), verifies its SHA-256 digest against `release.json`, and
  checks with Android's `PackageManager` that the package name matches, `versionCode` is
  strictly higher, and the signing certificate set matches the installed app. Any failed
  check deletes the file and refuses installation. Valid APKs are streamed into an Android
  `PackageInstaller` session (prompting once for "Install unknown apps" permission if not
  already allowed). No download or install runs while the app is locked, and results that
  arrive while locked are dropped.
- **Release build type only**: debug (`.debug`) and minified (`.minified`) builds keep
  in-app updates disabled because they use different package IDs and signing keys.

To build and install from this checkout with the release key already configured:

1. From `fork/android`, run `scripts/release.sh --require-release-key`. The script
   prints the folder containing the signed `app-release.apk`.
2. With the phone connected by USB debugging or paired wireless adb, run
   `adb -s <device> install --user 0 -r <folder>/app-release.apk`.
3. On first sign-in, enter your Frigate address and credentials. If your server uses a
   self-signed certificate, compare its fingerprint with the one shown by your browser
   before choosing **Trust**. Away from home, connect Teleport in WiFiman first.

### Staying signed in

By default, a login lasts 24 hours and Frigate renews it only during the last
30 minutes. A phone opened about once a day can miss that window. For a 90-day
login, set these values in the server's Frigate configuration:

```yaml
auth:
  session_length: 7776000   # 90 days
  refresh_time: 7689600     # any use after the first day renews it to 90 days
```

Once a login is a day old, using the app or web UI renews that session for
another 90 days. An unused session expires 90 days after sign-in or its last
renewal. Someone using a copied cookie can keep renewing it until it is revoked.
In this fork, signing out while connected, changing the password, or ending the
session in Settings revokes it immediately (E26).

### Away from home: the built-in WireGuard tunnel

The app can carry its own WireGuard tunnel, used only when the server does not answer
directly, and only for the app's own connections (the rest of the phone is untouched).

1. On the VPN server create a client and download its `.conf` file. On a UniFi gateway:
   **Settings > VPN > VPN Server**, a **WireGuard** server, **Add Client**, then
   **Download** the configuration.
2. Copy the file to the phone, then in the app open **Settings > Remote access > Set up
   WireGuard** and pick it. When the app first needs the tunnel away from home,
   tap **Allow the VPN connection** to give Android consent.

The viewer checks the Frigate version endpoint without credentials. It uses the same
certificate trust as the session, including the saved self-signed certificate. Over the
app tunnel, this fresh request starts traffic even with keepalive off. On a network or
DNS change the viewer checks the route again. A healthy roaming tunnel stays up. If
Frigate stops answering through it, the viewer looks up the gateway again on the
underlying network and tries a fresh setup, using the other address family if available.

Returning to a recently verified network within three minutes can skip the LAN check.
The tunnel normally closes 60 seconds after leaving the viewer. **Keep the tunnel open
after leaving** also offers 5 and 15 minutes. A clip save holds it open until the save
finishes. Opening Frigate refreshes placed widgets once the viewer selects a route
for this visit, even if the version endpoint temporarily returns a server error. The refresh arrow also works over home Wi-Fi or an existing VPN such as Teleport.
The widget shows the last saved picture and its local fetch time when the recorder is
unreachable. Leaving Frigate refreshes the alert count, including after a short visit.
Resizing a widget uses its saved picture. Require unlock hides widget images, and
signing out clears the private thumbnails. Use a Frigate address the VPN routes to,
such as the recorder's LAN address.

**Using Teleport or another VPN app.** In **Settings > Remote access**, choose **Use
another VPN app** for route status and retry without importing a
WireGuard file. If the server is unreachable at sign-in or on Cameras, **Open WiFiman**
opens Ubiquiti's app, or its Google Play listing. Connect Teleport in WiFiman and return
to the viewer. It checks the route and retries the pending load.

In built-in WireGuard mode the viewer also uses an existing VPN that reaches Frigate.
When that VPN cannot reach the server, **Use the app's tunnel instead** requests an
explicit switch. Cancel to keep the existing VPN. **Open Android VPN settings** lets
you inspect always-on or managed VPN policy. With an imported profile, **Start the tunnel anyway** uses
WireGuard for this visit even if the direct check answered or automatic use is off.

When it does not connect, **Settings > Remote access > Connection log** shows each step: the
direct check (which network, how long, what failed), the tunnel starting, and the bytes
sent and received while it waits for the VPN server. The log distinguishes a VPN server
handshake, an answer from Frigate, a check that requires a login, and a
loaded camera picture. Route generations identify which observations belong together.
A 5xx response over verified HTTPS can identify the configured origin during an outage.
A working tunnel stays up in that case. A rejected certificate or a generic HTTP proxy
error lets the viewer try WireGuard.
After a failed tunnel check, the viewer looks up the endpoint again. A recent peer
handshake keeps the service running on an unchanged endpoint. A changed endpoint or
an unresponsive peer can trigger a fresh setup and an alternate address family.
While the viewer is open, it retries a temporary VPN startup failure or a failed
endpoint lookup, or sends another Frigate probe, after waits of 5, 10, 20, 40
and 40 seconds. This also generates handshake traffic on an idle sign-in screen.
Retry starts a fresh round.
The sign-in screen also has a **Connection log** button. **Copy** or **Share**
gives a report with WireGuard's own log lines added. It never contains the keys, and
addresses in it, IPv4 and IPv6, are cut to their kind and last number (`public …14`); host
names are cut to their ending (`a hostname ending .org`). WireGuard's
`UAPIOpen: mkdir /data/data/com.wireguard.android: permission denied` is harmless, and the
report says so. With a debug build, `adb logcat -s FrigateTunnel` shows the same
steps; release builds keep them in the app.

What the log's messages usually mean:

- **"Direct check: answered over Wi-Fi"** and the tunnel stays off: you are home, or the
  server address is reachable from where you are. Nothing to fix.
- **"Direct check: answered through another VPN"**, then **"Reached through another VPN"**:
  a VPN app such as Teleport reaches the server, so the tunnel stays off. Nothing to fix.
- **"Another VPN is on and does not reach the server"**: that VPN does not route to the
  server's address. Turn it off, fix its routes, or choose **Use the app's tunnel
  instead** in Settings.
- **"No answer yet … sent N bytes, received 0 bytes"**: the phone sends handshakes and the
  VPN server never replies. Check, in order:
  1. This phone's client is on the server: saved before the file was downloaded (on UniFi,
     **Apply Changes** after **Add Client**), and not deleted or re-created since. A
     WireGuard server ignores a key it does not know without a word, so a re-created client
     needs its new file. On UniFi, the client list's **Active Clients** stays 0. Check the
     VPN server is on, too.
  2. The report's "VPN server" line. "a private IPv4 address" or "a carrier-grade NAT
     address" cannot be reached from the internet: your gateway is behind another router
     or your ISP's NAT. Forward the UDP port on the router in front, or use a different
     remote access method.
  3. The UDP port is open to the internet. Some mobile networks block UDP, so try from
     another Wi-Fi too.
  4. The official WireGuard app with the same file. If it does not connect either, the
     cause is the server or the network, not this app.
- **"Tunnel did not start: Android did not start the VPN"**: another VPN app is on, possibly
  set as always-on in Android's VPN settings. Only one VPN runs at a time.
- **"received" grows but the cameras do not load**: the tunnel works but does not route
  to the server. The file's AllowedIPs must cover the server's address (the UniFi default,
  all traffic, does).

## Build

Release APKs carry native code for 64-bit devices only, arm64 and x86_64 (WireGuard's
library is about 3.4 MB per ABI); debug APKs include every ABI.

Requires Android 10 or later (`minSdk 29`, `targetSdk 36`) on the device. Building requires
JDK 21 and the Android SDK (`compileSdk 37`) with `platforms;android-37`, `build-tools`,
`platform-tools`, and `cmdline-tools` (for `retrace`). Local CI defaults `ANDROID_HOME` to
`~/Library/Android/sdk` on macOS when it is unset.

```bash
./gradlew :app:assembleDebug        # app/build/outputs/apk/debug/app-debug.apk
./gradlew :app:testDebugUnitTest    # unit tests (JVM, no device needed)
./gradlew :app:connectedDebugAndroidTest # on-device smoke tests (a phone or emulator)
./gradlew -Pfrigate.testBuildType=minified :app:connectedMinifiedAndroidTest # the same, on the R8 build
./gradlew :app:lintDebug
./gradlew spotlessApply             # format with ktlint (spotlessCheck verifies)
./gradlew :app:detekt               # static analysis (config/detekt.yml)
./gradlew :app:koverHtmlReportDebug # test coverage, app/build/reports/kover/htmlDebug
scripts/check.sh                    # everything CI runs; --fix formats first
scripts/check.sh --quick            # only detekt and the unit tests, while working
```

Local CI runs `scripts/check.sh` for Android changes. It checks formatting, detekt,
unit tests, lint, the debug and minified release builds, and that the device tests'
keep rules are current, and runs the tests of the scripts in `scripts/`. Kover enforces the 90% unit test line coverage floor in
`app/build.gradle.kts`, and any Kotlin compiler warning in the app, its unit tests
or its device tests fails the build. Its release build stays in `app/build/outputs/`
only until the next build; `scripts/release.sh` keeps a copy with its R8 mapping
(see Release signing).

The tests in `app/src/androidTest` exercise the Android Keystore, encrypted settings,
VPN permissions, and the sign-in screen. The sign-in test enters credentials, accepts
the plain HTTP prompt, and checks that the camera from the authenticated config appears.
It uses a temporary settings store and a MockWebServer on device loopback.
The full `scripts/check.sh` builds both debug and minified device-test APKs without
a device. Local CI also runs them when an emulator is attached and device-relevant files change. Use
`--device` to request them explicitly. See [local CI](../LOCAL-CI.md).
Both Android workflows under `.github/workflows/` are dormant while Actions is disabled.

R8 drops whatever the app itself does not use, which includes code only the device
tests call, so the minified build adds `app/proguard-device-tests.pro`, generated by
`scripts/device-test-keep-rules.sh` from the compiled tests. For each referenced Kotlin multifile
facade part, the generator also preserves the names of surviving parts in that
facade. They can still be optimized or removed, and the rule keeps no members.
This keeps package-private superclasses accessible when R8 merges or renames
classes. The shipping release uses only its ordinary rules. Rerun the script after
changing the device tests, the dependencies, or app code the device tests call, and
commit the result; a stale file fails the minified run with a missing class or method.
The full `scripts/check.sh` runs it with `--check`, which fails when the committed
file differs from what the compiled code needs, so a stale file shows up in the gate
even when local CI does not run the device tests.

### Screenshot tests

Roborazzi screenshot tests render key screens, states, landscape layouts, and large-text
variants under Robolectric with [Roborazzi](https://github.com/takahirom/roborazzi). The
suite spans `ScreenshotTest`, `StartupScreenshotTest`, `TextScaleTest`,
`TimelineScreenshotTest`, `PlayerAndHeaderScreenshotTest`, `RemoteAccessScreenshotTest`,
`PausedPlayerScreenshotTest`, and `ReviewOutageTest`, with about 60 golden PNGs committed
in `app/src/test/screenshots`. Every unit test run (so `scripts/check.sh` and CI too)
compares against them and fails on a difference, leaving the new image and a diff
(`*_actual.png`, `*_compare.png`) in `app/build/outputs/roborazzi` in the checkout that ran the tests. After an intended
visual change, re-record them, look at the new images, and commit them:

```sh
./gradlew :app:recordRoborazziDebug
```

### Dependency updates

Once a month, run `scripts/outdated.sh` from `fork/android` with uv installed.
It uses Python 3.11 and the fork's pinned XML parser to compare pinned libraries, Gradle plugins and ktlint with Google
Maven and Maven Central. Stable pins stay on stable releases. A prerelease pin
can also report newer prereleases. The Compose BOM controls its unpinned
libraries. Dependabot is configured for security updates only.

[OSV-Scanner v2](https://google.github.io/osv-scanner/installation/) is
required on your `PATH` (on macOS, install with `brew install osv-scanner`).
`scripts/outdated.sh` and CI's `locks` gate both run
`fork/scripts/lock-audit.py` to scan `gradle/verification-metadata.xml` for
advisories across runtime, build and test dependencies; missing `osv-scanner`,
an unreviewed advisory or an incomplete check returns a nonzero exit code.
Available version updates are informational. If an advisory truly does not
apply and must be deferred, record an explicit entry in
`fork/audit-exceptions.json` with `"package": "maven:<group>:<artifact>"`,
`"id"`, `"reviewed": "YYYY-MM-DD"` and `"reason"` (no blanket ignores; stale
entries fail CI once resolved).

Gradle checks every dependency against the SHA-256 sums in
`gradle/verification-metadata.xml`, so a tampered or swapped download fails the build.
After changing a version in `gradle/libs.versions.toml`, regenerate the file over the
tasks CI runs and review the diff:

```sh
./gradlew --write-verification-metadata sha256 spotlessCheck :app:detekt \
    :app:testDebugUnitTest :app:koverXmlReportDebug :app:koverVerifyDebug :app:lintDebug :app:assembleDebug \
    :app:assembleRelease :app:assembleDebugAndroidTest
./gradlew --write-verification-metadata sha256 -Pfrigate.testBuildType=minified \
    :app:assembleMinified :app:assembleMinifiedAndroidTest
```

aapt2 ships one jar per platform and only the local one is downloaded, so add the
Linux jar's sum from Google Maven's `aapt2-<version>-linux.jar.sha256` if needed
for Linux builds.

A clean Gradle cache fetches files (parent POMs and BOMs) that a warm cache can
skip. Repeat the commands above with
`GRADLE_USER_HOME` set to a new empty folder and `--dry-run` added, which writes
`gradle/verification-metadata.dryrun.xml`; keep every entry from both files in
`verification-metadata.xml`, then delete the dry-run file.

## How it talks to Frigate

### Tested server range and fallbacks

On each new session, the app reads `GET /api/version`, and Settings compares its `<major>.<minor>` series against `0.18` (`TESTED_SERVER_SERIES` in `ui/ServerVersionNotice.kt`, ledger `A9`; fork base `0.18.3`). For a server outside the `0.18.x` series, Settings shows a dismissible warning; no other screen warns, and access is never blocked.

Several endpoints have 404 fallbacks so the app still runs against an upstream or older 0.18 server without fork-only routes:

- `GET /api/fork/app/config` falls back to `GET /api/config`.
- `GET /api/<camera>/recordings/coverage?timelines=true` falls back to `GET /api/<camera>/recordings`.
- `GET /api/jobs/export/<id>` falls back to `GET /api/exports/<id>`.

The wire payloads exercised by the app are pinned as golden fixtures in `app/src/test/resources/contract/` and verified on both sides by `frigate/test/http_api/test_http_fork_viewer_contract.py` and `ServerContractTest.kt` (`D85`).

### HTTP and WebSocket endpoints

| Method | Path | Used for | Origin |
| ------ | ---- | -------- | ------ |
| `GET` | `/api/version` | Direct/tunnel route probes, TLS certificate check, Settings version, and `0.18` series compatibility notice (`A9`) | upstream |
| `POST` | `/api/login` | Sign in with `{user, password}`; JWT arrives in `Set-Cookie` (`frigate_token` by default) and is sent back as a cookie so Frigate renews it | upstream |
| `GET` | `/api/logout` | Sign out without following redirects; revokes the session immediately on this fork's server | upstream (revocation: fork-only `E26`) |
| `GET` | `/api/profile` | Current username, role (admin check for camera controls), `allowed_cameras` (alert polling), session verification after auth errors, and server `Date` header for clock-skew offset | upstream |
| `GET` | `/api/fork/app/config` | Primary camera list, presentation fields, go2rtc `stream_names` (including generated transcode streams), object attributes, `refresh_time`, and `semantic_search_enabled`; falls back to `/api/config` on 404 | fork-only (`G21`, `B67`) |
| `GET` | `/api/config` | Fallback config on 404 from `/api/fork/app/config`; reads cameras, masked go2rtc stream names, attributes, `refresh_time`, and `semantic_search.enabled` | upstream |
| `GET` | `/api/stats` | Server, detector, CPU/GPU, and per-camera health statistics | upstream |
| `GET` | `/api/<camera>/latest.jpg?height=<h>&cache=<ms>` | Camera tiles, live-video fallback, and home-screen widgets; inspects `X-Frigate-Offline` and `X-Frigate-Placeholder` headers | upstream (`X-Frigate-Placeholder`: fork-only `AN26`; headers in OpenAPI: `B54`) |
| `GET` | `/api/<camera>/ptz/info` | Camera ONVIF PTZ capabilities (`pt`, `zoom`) and saved presets | upstream |
| `GET` | `/api/review` | Rolling 24 h review list, day pagination, search, timeline marks, and alert polling (`after`, `before`, `cameras`, `labels`, `severity`, `reviewed`, `limit`); reads `Date` header for server time offset. The default 24 h window applies only when both `after` and `before` are omitted, and explicit `limit` is capped at `0..8000` | upstream (bounds: `B62`; limit cap: fork-only `G25`) |
| `GET` | `/api/review/<id>` | Load a single review item by ID (notifications and deep links) | upstream |
| `GET` | `/api/review/event/<event_id>` | Open the review item containing a tracked object from search | upstream |
| `GET` | `/api/review/summary?timezone=<tz>[&cameras=<c>]` | Per-day alert and detection counts for the Review calendar | upstream |
| `GET` | `/api/review/activity/motion?cameras=<c>&after=<s>&before=<e>&scale=<n>` | Motion activity buckets drawn on the recording timeline | upstream |
| `GET` | `/api/review/<id>/preview?format=mp4` | Time-compressed review preview clip (clipped to 10 s) | upstream |
| `POST` | `/api/reviews/viewed` | Mark review IDs reviewed (`reviewed: true`) or undo (`reviewed: false`) | upstream |
| `GET` | `/clips/review/<file>` | Review thumbnail image (built from `thumb_path` with `/media/frigate/` stripped) | upstream |
| `GET` | `/api/events/search?after=<s>&before=<e>&query=<q>&search_type=thumbnail,description&limit=200[&cameras=...&labels=...]` | Semantic description and thumbnail search when `semantic_search_enabled` is true | upstream |
| `GET` | `/api/events/<id>` | Tracked object details (description, sub-labels, attributes, license plates) | upstream |
| `GET` | `/api/events/<id>/thumbnail.webp` | Tracked object thumbnail in search results | upstream |
| `GET` | `/api/events/<id>/snapshot.jpg` | Tracked object snapshot for moments and sharing | upstream |
| `GET` | `/api/labels` | Tracked object labels for Search and alert filter pickers | upstream |
| `GET` | `/api/<camera>/recordings/coverage?after=<s>&before=<e>&timelines=true` | Realized VOD playlist spans (`timelines.auto`) so timeline wall time stays aligned across recording gaps and keyframe back-snaps; falls back to `/recordings` on 404 | fork-only (`B17`, `B54`) |
| `GET` | `/api/<camera>/recordings?after=<s>&before=<e>` | Fallback recording segments when `recordings/coverage` returns 404 | upstream |
| `GET` | `/api/<camera>/recordings/summary?timezone=<tz>` | Dates with retained recordings for the camera timeline picker | upstream |
| `GET` | `/api/<camera>/recordings/<timestamp>/snapshot.jpg[?height=<h>]` | Recorded frame for timeline scrubbing, frame-window strips, and review snapshot fallback | upstream |
| `GET` | `/vod/<camera>/start/<s>/end/<e>/index.m3u8` | HLS playback of camera recordings and review clips | upstream |
| `POST` | `/api/export/<camera>/start/<s>/end/<e>` | Start a clip export (`{"source":"recordings","name":"..."}`) and return `export_id` | upstream |
| `GET` | `/api/exports` | Saved Clips list, a page at a time (`G30`): `?limit=100` for the newest, then `?limit=100&before=<date>&before_id=<id>` with the last row's date and ID as the list nears its end, until a page comes back short or adds no new export (a server without the cursor ignores it and sends every export). Also interrupted-export recovery (`?cameras=<c>&start_date=<s>&end_date=<s>`) | upstream (`limit`/`before`/`before_id`: fork-only `G25`) |
| `GET` | `/api/exports/<id>` | Poll or confirm one export's completion and `video_path`; in Saved Clips, follow the rows still in progress and add exports the app started that the pages read do not have | upstream |
| `GET` | `/api/jobs/export/<id>` | Poll export job status, error message, and requested range; falls back to `/api/exports/<id>` on 404. In Saved Clips, tell an export the app started whose job is still queued or running, which the server does not list yet, from one that ended | upstream |
| `POST` | `/api/exports/delete` | Delete a saved clip (`{"ids":["<id>"]}`) | upstream |
| `GET` | `/exports/<file>` | Play or download a finished export MP4 (built from `video_path` with `/media/frigate/` stripped) | upstream |
| `WS` | `/ws` | Live event feed and camera command channel (`{"topic","payload"}` JSON frames) | upstream (close code `4401`: fork-only `E27`) |
| `WS` | `/live/mse/api/ws?src=<stream>` | go2rtc fragmented-MP4 MSE live video behind Frigate auth, played by ExoPlayer (`MseDataSource`); falls back to snapshots if unavailable. A `4401` close is handled as a refused session, though the server sends that code only on `/ws` | upstream |

### WebSocket topics (`/ws`)

Messages are JSON objects with `topic` and `payload` fields (`data/EventFeed.kt` and `ui/CameraControl.kt`):

- **Read**:
  - `reviews`: `new`, `update`, and `end` payloads carrying the updated `ReviewItem` under `after`.
  - `camera_activity`: initial per-camera state snapshot (motion, non-stationary objects, and switch states; `record` is mapped to `recordings`).
  - `<camera>/motion`: `ON` or `OFF` live motion state.
  - `<camera>/<switch>/state`: `ON` or `OFF` for `detect`, `recordings`, `snapshots`, `audio`, `enabled`, and `motion`.
- **Sent**:
  - `onConnect` (empty payload): sent after connecting (and after any queued safety PTZ stops) to request the initial `camera_activity` snapshot.
  - `<camera>/<switch>/set` (`ON` or `OFF`): toggle camera switches (admin accounts only).
  - `<camera>/ptz` (`MOVE_UP`, `MOVE_DOWN`, `MOVE_LEFT`, `MOVE_RIGHT`, `ZOOM_IN`, `ZOOM_OUT`, `STOP`, or `preset_<name>`): ONVIF PTZ control (admin accounts only; replays `STOP` on reconnect if a stop did not reach the server).

### Request headers

- Session cookie: once signed in, every request to the server, WebSocket upgrades included, carries the JWT in the cookie the login's `Set-Cookie` named (`auth.cookie_name` on the server, `frigate_token` by default). The app sends it to that server only, and takes a renewed token from a `Set-Cookie` on any reply from it. Without a login (port 5000) there is no cookie.
- `X-CSRF-TOKEN: 1` on every request that is not a `GET` (`data/Http.kt`). Frigate refuses such a request when it has an `Origin` header but no `X-CSRF-TOKEN`, and checks only that the header is there (`check_csrf` in `frigate/api/fastapi_app.py`).

### Special response headers and close codes

- `X-Frigate-Offline: true` on `GET /api/<camera>/latest.jpg` (upstream, declared in OpenAPI by `B54`): the camera is offline and the body is a cached preview frame. The app marks the camera offline and widgets keep their last live frame if one is cached.
- `X-Frigate-Placeholder: true` on `GET /api/<camera>/latest.jpg` (fork-only `AN26`, declared in OpenAPI by `B54`): neither a live frame nor a preview frame is available and the body is Frigate's `camera-error.jpg` placeholder. Widgets can skip reading the placeholder body and keep their cached picture.
- WebSocket close code `4401` (`session ended`, fork-only `E27`) on `/ws` (and handled on `/live/mse/api/ws`): the server revoked the session. The app checks `GET /api/profile` to confirm the session ended before signing out and clearing cached widget images.

## Code layout

- Top-level (`com.jtn.frigateviewer`): `FrigateApp.kt` and `AppContainer.kt` form the
  composition root (shared `SettingsStore`, `RemoteAccess`, `MediaFiles`, and base
  `OkHttpClient`); `MainActivity.kt` hosts Compose, `LockGate`, and Picture-in-Picture;
  `ShortcutActivity.kt`, `ViewerShortcuts.kt`, and `WidgetLaunch.kt` handle launcher
  shortcuts and widget deep links; `AppPattern.kt` holds shared regular expressions.
- `data/`: the HTTP client and auth (`Http.kt`), the Frigate API (`FrigateApi.kt`), the
  live stream (`MseDataSource.kt`), models and saved settings.
- `tunnel/`: the app-only WireGuard tunnel (`RemoteAccess` decides when it is up,
  `DirectRoute` tries the server around it, `TunnelBackend` wraps WireGuard's library).
- `alerts/`: opt-in per-camera alert notifications (`AlertWorker` periodic WorkManager
  polling, `AlertCheck`, `AlertCursor`, `AlertNotifications`, `AlertSettings`, and
  `ObjectFilter`).
- `work/`: WorkManager background jobs (`ClipWorker` runs clip exports as an expedited
  data-sync foreground service with progress and result notifications in
  `ClipNotifications`/`ClipPermission`; `WidgetWorker` refreshes placed widgets in batches).
- `widget/`: home-screen camera widgets (`CameraWidget`, `WidgetSetupActivity`,
  `WidgetUpdates`, `WidgetPictures`, `WidgetChoices`, and `WidgetViews`).
- `hub/`: `HubStatusProvider` gives the owner's separate Hub app one line, such as
  "2 alerts to review · Person 4:12 PM", for its home screen.
- `ui/`: Compose screens, `AppViewModel` for session and navigation, and `ReviewStore`
  for the review list. `data/` has no Compose dependencies, and `ReviewStore` and the
  core `data/` classes are tested on the JVM against MockWebServer. Compose components
  such as the certificate prompt and review rows are tested on the JVM too, under
  Robolectric.
- `res/values/strings*.xml`: every user-facing text, with `<plurals>` for counts.
  Screens read them with `stringResource`; code without a Context (failures, notices,
  the widget's status) returns a `UiText` (`ui/UiText.kt`), which is put into words
  where it is shown. Lint's `HardcodedText` and `SetTextI18n` are errors. The tunnel
  log stays in English in code, since it is copied into bug reports.

**How a request picks its route.** On foreground, network changes, or outage checks,
`RemoteAccess` asks `DirectRoute` to probe `/api/version` directly on the active network
using the session's TLS trust. If the server answers directly or through another VPN app
(such as Teleport), the built-in WireGuard tunnel stays off and requests go straight over
the system network. When direct access fails and built-in WireGuard is enabled (or started
manually), `RemoteAccess` brings up the app-scoped tunnel and verifies reachability over
it, then publishes a settled `RouteDecision` and increments `routeChanges` so `Http.kt`
sessions, `/ws` feeds, live video, and widgets reconnect on the active route.

## Security notes

- The password is never stored. The JWT is encrypted with a key kept in the Android
  Keystore, and it and the settings live in the app's private storage, which is
  excluded from backups and device transfer.
- The WireGuard file, private key included, is encrypted with the same Keystore key and
  is never logged or shown. Its tunnel is limited to this app whatever the file says.
- With **Require unlock** on, the viewer is kept out of screenshots, screen recordings
  and Recents, locked or not.
- With **Self-signed certificate** on, only the certificate you trusted is accepted. If
  it changes, the app signs out and shows the new fingerprint at sign-in.
- Plain HTTP (port 5000) is allowed because Frigate often runs that way on a LAN.
  Anything sent over it is unencrypted, so the app refuses to send a password over
  HTTP to an address that is not on a private network (or a Tailscale address).
  HTTP consent recognizes network settings. A different network using the same router
  defaults can match and receive your credentials. HTTPS authenticates the recorder.
  The built-in tunnel encrypts traffic and authenticates its WireGuard peer.
- The status provider (`hub/`) is exported but answers only the Hub app, checked by its
  package name and signing certificate. It is read-only, never starts the tunnel, and
  with **Require unlock** on it tells nothing about alerts and does not contact the server.
- Release builds are signed with a release key when one is set up (see "Release
  signing" below), and otherwise with this machine's debug key. With the debug key,
  updates install over the existing app only from the same machine: keep a copy of
  `~/.android/debug.keystore` and restore it on a new computer before building, or the
  phone will refuse the update until the app is uninstalled (which signs you out).
- The tunnel log goes to the system log (`adb logcat`) only in debug builds.

### Release signing

From `fork/android`, `scripts/release.sh` builds the release APK, signed as described
below, and keeps a copy outside the repository, so a stack trace from that build can
still be decoded after the next build replaces `app/build`. `scripts/install.sh`
builds releases through it, so every release it installs is kept. With `--no-build`
it installs the last build from `app/build` as it is and keeps nothing new, since
that build may not match the current commit.

Each build goes to
`${XDG_DATA_HOME:-$HOME/.local/share}/frigate-android/releases/<versionCode>-<commit>/`,
with the first 12 characters of the commit; set `FRIGATE_ANDROID_RELEASE_DIR` to
keep them elsewhere, outside the repository. If older kept builds remain in
`~/.cache/frigate-android/releases`, the script prints a one-line note naming
both folders and leaves the older folder untouched. The script prints the
directory. It holds `app-release.apk`, R8's `mapping.txt`, and
`metadata.properties` with the versionName, versionCode, full commit, whether
the tree had uncommitted changes, the UTC build time, `signing` (`release` or
`debug`), and `signingCertSha256` (the SHA-256 digest of the APK's signing
certificate from `apksigner`). Building the same commit again replaces its copy.

A build with uncommitted changes is kept too, after a warning, since that is what
gets installed while trying a change. No commit holds its source, so it goes to its
own `<versionCode>-<commit>-dirty-<UTC time>/` with `dirty=true` and is never
replaced.

To decode a minified stack trace, save it to a file and give `retrace` (from the
Android SDK command-line tools) the mapping kept with the APK that was installed:

```bash
"$ANDROID_HOME/cmdline-tools/latest/bin/retrace" \
  ~/.local/share/frigate-android/releases/<versionCode>-<commit>/mapping.txt crash.txt
```

A dedicated release key, kept with a backup, lets any machine you copy it to build
updates. Create it once (keytool comes with the JDK); it asks for a password, which
the key shares:

```bash
keytool -genkeypair -v -keystore ~/.android/frigate-release.jks -alias frigate \
  -keyalg RSA -keysize 4096 -validity 10000 -dname "CN=Frigate Viewer"
```

Then add these four lines to `~/.gradle/gradle.properties` (outside the repository,
so they are never committed), with the keystore's absolute path, since Gradle does
not expand `~`:

```properties
FRIGATE_RELEASE_KEYSTORE=/absolute/path/to/.android/frigate-release.jks
FRIGATE_RELEASE_KEYSTORE_PASSWORD=the password you chose
FRIGATE_RELEASE_KEY_ALIAS=frigate
FRIGATE_RELEASE_KEY_PASSWORD=the same password
```

Environment variables with the same names work too, as on CI. With none of the four
set, `assembleRelease` signs with the debug key as before; with only some set, the
build stops and names the missing ones. Pass `--require-release-key` to
`scripts/release.sh` to make Gradle stop before building unless all four are set
(in either place) and to refuse to keep an APK signed with the debug key. The
kept `signing` value comes from the APK's certificate: `debug` for Android's debug
certificate (`CN=Android Debug`), otherwise `release`. Check which key signed an APK with
`apksigner verify --print-certs app/build/outputs/apk/release/app-release.apk`.

Android only installs an update signed with the same key as the installed app, so
switching from the debug key to the release key needs one uninstall of the app,
which signs you out and drops its settings and tunnel file. After that, every
release build signed with the release key installs over it. Back up the keystore
and its password: losing them means another uninstall.

`fork/android/release-cert.sha256` records the public SHA-256 digest of the expected
update signing certificate (from `apksigner verify --print-certs`; it is a public
certificate fingerprint, never secret key material). By owner choice, the build
machine's debug keystore (`~/.android/debug.keystore`) is the pinned update key because
every release so far and the app installed on the owner's phone already use it. Back up
`~/.android/debug.keystore` yourself outside the repository (scripts never copy or print
it): losing that keystore breaks in-app updates, and switching to a different signing
key later requires uninstalling and reinstalling the app (which signs you out and drops
its saved settings and tunnel file). `scripts/publish-release.py` accepts a debug-signed
APK only when its signing certificate SHA-256 equals `fork/android/release-cert.sha256`,
and refuses any other certificate (debug or release).

## Releasing

Cut a new Android release from a clean checkout once the changes for it are ready:

1. **Bump the version** in `app/build.gradle.kts` (`defaultConfig`). Increment
   `versionCode` by 1 on every release (Android requires a strictly increasing integer
   to install updates over an earlier build) and update `versionName` (patch bump for
   fixes or server-contract updates, minor bump for new user-facing features). Commit
   the bump with its ledger row under `fork/ledger/<ID>.md` and open a PR targeting
   `next`.
2. **Run local CI with device tests** before merging, with an emulator (or phone)
   attached: `python3 fork/scripts/local_ci.py pr <n> --device` (see
   [local CI](../LOCAL-CI.md)). This runs `scripts/check.sh` plus the debug and
   R8-minified instrumented tests in `app/src/androidTest`.
3. **Build, sign, and keep the release artifacts** from a clean checkout of the
   merged commit. Run `scripts/release.sh` from `fork/android` (using the pinned build
   machine debug key, or pass `--require-release-key` if you have moved to a dedicated
   release keystore; `scripts/install.sh <host:port>` also builds through it for a local
   install over wireless debugging). As described in [Release signing](#release-signing),
   `scripts/release.sh` runs `:app:assembleRelease` and saves `app-release.apk`, R8's
   `mapping.txt`, and `metadata.properties` (including `commit`, `signing`, and
   `signingCertSha256`) outside the repository under
   `${XDG_DATA_HOME:-$HOME/.local/share}/frigate-android/releases/<versionCode>-<commit>/`
   (or `$FRIGATE_ANDROID_RELEASE_DIR`).
4. **Publish the GitHub release (owner only)**: from `fork/android`, preview with
   `scripts/publish-release.py` (which defaults to `--dry-run` and selects the newest
   kept release directory by `versionCode`, or pass a specific directory). The script
   refuses dirty builds (`-dirty-` or `dirty=true`), APKs whose signing certificate
   SHA-256 does not equal `fork/android/release-cert.sha256` (accepting a debug-signed
   APK only when it matches that pin), commits not yet on `jtn0123/frigate`, and
   existing `android-v<versionName>` tags. When ready, pass `--publish` (with an optional
   `--notes-file`; otherwise notes list the Android ledger rows added since the previous
   `android-v*` tag). It writes `release.json` and `frigate-viewer-<versionName>.apk`
   (re-hashing the copy before upload) and runs
   `gh release create android-v<versionName> --repo jtn0123/frigate --target <commit> --title "Frigate Viewer <versionName> (Android)" --latest=false`
   so the tag lands on the exact built commit and the server `fork/*` release remains
   marked Latest. `mapping.txt` is never uploaded. Only the owner creates or publishes
   releases and tags.
