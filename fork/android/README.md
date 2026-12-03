# Frigate Viewer (Android)

A native Android client for a [Frigate NVR](https://frigate.video) server, built with
Kotlin and Jetpack Compose.
Tested server range: Frigate 0.18.x (fork base 0.18.2).

## Features

- **Sign in** with Frigate's own login on port 8971, or with no login on port 5000.
  For Frigate's self-signed certificate, the app shows its SHA-256 fingerprint once
  for you to trust, then accepts only that certificate.
- **Cameras**: every camera as a tile, refreshed from `latest.jpg` every 5 seconds while
  on screen (every 15 seconds on mobile data or away from home), with its unreviewed
  count and last activity. One or two columns.
- **Camera detail**: real-time live video from go2rtc, with HD/SD, mute and fullscreen;
  the last 15 minutes, hour or 6 hours of recordings; and the camera's activity for
  the last 24 hours. Live video stops while the app is in the background.
- **Review**: alerts and detections from the last 24 hours, filtered by severity and
  camera and grouped by day. Each opens its recording, with Older and Newer to step
  through. Swipe a row either way to mark it reviewed, with Undo for a few seconds.
  "Mark all reviewed" asks first.
- **Settings**: server details, the trusted certificate, whether to track what is left
  to review (turn it off to drop the counts, badges and Mark reviewed controls and just
  browse activity), whether opening an item marks it reviewed on the server (on by
  default, as in the web UI), the color theme (T3 Code's six dark themes), and sign out.

The app reopens on the same screen after Android stops it in the background.

## Install on your phone

1. Choose Wi-Fi or USB. For Wi-Fi, turn on **Wireless debugging** and pair the phone with adb if needed.
   From `fork/android`, run `scripts/install.sh <host:port>` with the connection
   address on the phone. It builds and installs the release APK for the main user,
   and keeps a copy with its R8 mapping (see Release signing). Add `--debug` for a
   debug build.
2. For USB instead, turn on USB debugging, connect the phone, and run
   `./gradlew :app:assembleDebug` followed by
   `adb install --user 0 -r app/build/outputs/apk/debug/app-debug.apk`.
3. Open **Frigate**, enter the server address, for example `https://192.168.1.10:8971`,
   with your Frigate username and password, and turn on **Self-signed certificate** if
   Frigate uses its default one.
4. Compare the fingerprint the app shows with the one your browser shows for the same
   address, then tap **Trust**.

The phone has to reach the server, so use your home network or a VPN when away.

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
another VPN app (such as Teleport)** for route status and retry without importing a
WireGuard file. If the server is unreachable at sign-in or on Cameras, **Open WiFiman**
opens Ubiquiti's app, or its Google Play listing. Connect Teleport in WiFiman and return
to the viewer. It checks the route and retries the pending load.

In built-in WireGuard mode the viewer also uses an existing VPN that reaches Frigate.
When that VPN cannot reach the server, **Use the app's tunnel instead** requests an
explicit switch. Cancel to keep the existing VPN. **Open Android VPN settings** lets
you inspect always-on or managed VPN policy. With an imported profile, **Start the tunnel anyway** uses
WireGuard for this visit even if the direct check answered or automatic use is off.

When it does not connect, **Settings > Remote access > Tunnel log** shows each step: the
direct check (which network, how long, what failed), the tunnel starting, and the bytes
sent and received while it waits for the VPN peer. The log distinguishes a peer
handshake, an answer from Frigate, an anonymous request that requires sign-in, and a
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
The sign-in screen also has a **Tunnel log** button. **Copy** or **Share**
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

Requires JDK 21 and the Android SDK (compileSdk 37).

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
unit tests, lint, and the debug and minified release builds, and runs the tests of
the scripts in `scripts/`. Kover enforces the 90% unit test line coverage floor in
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
changing the device tests or the dependencies, and commit the result; a stale file
fails the minified run with a missing class or method.

### Screenshot tests

`ScreenshotTest` renders the sign-in screen, Settings, the review list and camera grid
skeletons, and an empty state on a phone-sized screen under Robolectric, with
[Roborazzi](https://github.com/takahirom/roborazzi). The golden images are committed in
`app/src/test/screenshots`, and every unit test run (so `scripts/check.sh` and CI too)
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

With [OSV-Scanner v2](https://google.github.io/osv-scanner/installation/) on
your PATH, the same command checks the Gradle verification metadata for
advisories, including build and test dependencies. Available versions are
informational. An advisory or an incomplete check returns a nonzero exit code.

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

| Feature        | Endpoint |
| -------------- | -------- |
| Login          | `POST /api/login`. The JWT arrives in `Set-Cookie` and is sent back as that cookie, so Frigate renews it before it expires. |
| Sign out       | `GET /api/logout`, so the token stops working on the server rather than when it expires |
| Cameras        | `GET /api/config`, which also gives the go2rtc stream names (with credentials masked) |
| Snapshots      | `GET /api/<camera>/latest.jpg?height=<height>` |
| Review list    | `GET /api/review?after=&limit=` (filters apply on the phone) |
| Mark reviewed, and Undo  | `POST /api/reviews/viewed` (`reviewed: false` to undo) |
| Thumbnails     | `/clips/review/<file>` (from `thumb_path`) |
| Recordings     | `/vod/<camera>/start/<s>/end/<e>/index.m3u8` (HLS) |
| Live video     | `wss://<server>/live/mse/api/ws?src=<stream>`, go2rtc's MSE stream behind Frigate's auth, the same one the web UI uses |

Live video is fragmented MP4 over the WebSocket, played by ExoPlayer (`MseDataSource`).
When it cannot start, the camera falls back to refreshing snapshots.

## Code layout

- `data/`: the HTTP client and auth (`Http.kt`), the Frigate API (`FrigateApi.kt`), the
  live stream (`MseDataSource.kt`), models and saved settings.
- `tunnel/`: the app-only WireGuard tunnel (`RemoteAccess` decides when it is up,
  `DirectRoute` tries the server around it, `TunnelBackend` wraps WireGuard's library).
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

Each build goes to `~/.cache/frigate-android/releases/<versionCode>-<commit>/`, with
the first 12 characters of the commit; set `FRIGATE_ANDROID_RELEASE_DIR` to keep them
elsewhere, outside the repository. The script prints the directory. It holds
`app-release.apk`, R8's `mapping.txt`, and `metadata.properties` with the
versionName, versionCode, full commit, whether the tree had uncommitted changes, and
the UTC build time. Building the same commit again replaces its copy.

A build with uncommitted changes is kept too, after a warning, since that is what
gets installed while trying a change. No commit holds its source, so it goes to its
own `<versionCode>-<commit>-dirty-<UTC time>/` with `dirty=true` and is never
replaced.

To decode a minified stack trace, save it to a file and give `retrace` (from the
Android SDK command-line tools) the mapping kept with the APK that was installed:

```bash
"$ANDROID_HOME/cmdline-tools/latest/bin/retrace" \
  ~/.cache/frigate-android/releases/<versionCode>-<commit>/mapping.txt crash.txt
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
build stops and names the missing ones. Check which key signed an APK with
`apksigner verify --print-certs app/build/outputs/apk/release/app-release.apk`.

Android only installs an update signed with the same key as the installed app, so
switching from the debug key to the release key needs one uninstall of the app,
which signs you out and drops its settings and tunnel file. After that, every
release build signed with the release key installs over it. Back up the keystore
and its password: losing them means another uninstall.
