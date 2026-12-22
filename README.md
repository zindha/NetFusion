<p align="center">
  <img src="app/src/main/res/mipmap-xxxhdpi/ic_launcher.png" width="112" height="112" alt="NetFusion logo">
</p>

<h1 align="center">NetFusion</h1>

<p align="center">
  <strong>Download one file over Wi-Fi and mobile data at the same time.</strong><br>
  Direct connections to the file host. No account or NetFusion server required.
</p>

<p align="center">
  <a href="https://github.com/zindha/NetFusion/stargazers"><img alt="GitHub stars" src="https://img.shields.io/github/stars/zindha/NetFusion?style=flat-square&amp;logo=github&amp;label=Stars&amp;color=0969DA"></a>
  <a href="#build"><img alt="Language: Kotlin" src="https://img.shields.io/badge/Language-Kotlin-7045C9?style=flat-square&amp;logo=kotlin&amp;logoColor=white"></a>
  <a href="#download"><img alt="Platform: Android 8.0 and above" src="https://img.shields.io/badge/Platform-Android%208.0%2B-087E67?style=flat-square&amp;logo=android&amp;logoColor=white"></a>
  <a href="LICENSE"><img alt="License: MIT" src="https://img.shields.io/badge/License-MIT-43546A?style=flat-square"></a>
</p>

<p align="center">
  <a href="#features">Features</a> ·
  <a href="#screens">Screens</a> ·
  <a href="#fusion-routing-local-vpn">Fusion Routing</a> ·
  <a href="#permissions-and-privacy">Privacy</a> ·
  <a href="#build">Build</a> ·
  <a href="#known-limitations-and-roadmap">Roadmap</a> ·
  <a href="#credits">Credits</a>
</p>

## Download

**[Download NetFusion v1.1.0 for Android](https://github.com/zindha/NetFusion/releases/download/v1.1.0/NetFusion-v1.1.0.apk)** · Signed APK · 3.73 MB · Android 8.0+

[GitHub release](https://github.com/zindha/NetFusion/releases/tag/v1.1.0) · [What's new](docs/releases/v1.1.0.md)

<details>
<summary>Verify the APK and signing certificate</summary>

Version code **5** · Minimum API **26** · File size **3,725,007 bytes**

SHA-256 checksum of the published APK:

```
e2c08118d9ad6423d5bcd92f4bb8a5a6dd3d061fd9848f5427a556aee182193f  NetFusion-v1.1.0.apk
```

Release signing certificate SHA-256:
`C7:65:2F:0D:79:ED:B6:68:F1:69:77:1B:BD:C6:B0:5C:6B:36:FC:06:55:95:A0:5D:95:16:B2:F4:B9:25:2A:89`

</details>

## Features

| | What you can do |
| :--- | :--- |
| **Multi-link downloads** | Use Wi-Fi and mobile data together when the file host supports range requests. |
| **Transfer queue** | Download up to three files at once and pause or resume each independently. |
| **Data controls** | Set a daily mobile budget and speed limits for individual links or all transfers. |
| **Live statistics** | See upload and download rates, daily usage and each link's share of a transfer. |
| **Fusion Routing · Beta** | Choose which apps use the local VPN. Each IPv4 or IPv6 connection stays on one link. |

### Start a download

1. Paste a direct file link, share it to NetFusion, or open it in the built-in browser.
2. In **Links**, enable the networks you want to use. Mobile data requires your consent.
3. Follow the transfer in **Downloads**. To change where new files go, open **Settings → Data → Downloads folder**.

<details>
<summary>How NetFusion splits, schedules and saves files</summary>

- NetFusion probes the URL with a `Range: bytes=0-0` request, learns the real size, and
  cuts the file into chunks: 1 MB up to 16 MB, 4 MB up to 256 MB, 8 MB above that.
- Each active transfer uses per-link workers pulling from a shared chunk queue, so a
  faster link naturally takes more work (up to 6 workers per transfer, at most 4 per link).
- Progress, per-link share, live speed, and ETA are shown for each running transfer, with
  aggregate throughput and per-link share across all active transfers.
- Up to three transfers run at once; additional downloads wait in the queue. Per-link and
  global speed caps, the daily cellular budget, and daily counters are shared across every
  active transfer.
- Completed files land in the shared Downloads folder under `Download/NetFusion/<category>`
  and open through the system viewer; no storage permission is requested. On Android 10+ the
  transfer writes directly into a pending MediaStore item that is published on completion;
  on Android 8–9 files stay in the app-specific directory (the shared folder is not writable
  there without legacy storage permissions, which the app does not ask for).
- In Settings → Data → Downloads folder, Android's system folder picker (Storage Access
  Framework) can select another destination on Android 8+. New downloads then save directly
  in that folder using the app's persisted read/write grant; existing files stay where they
  are, the grant can be reset to the default at any time, and no storage permission is added.

</details>

**Fusion Routing** is optional and off by default. Enable it in **Settings → Routing** and
approve Android's VPN prompt. NetFusion's own downloads stay outside the tunnel. You can
stop routing from the foreground notification. It never starts automatically at boot.

## Screens

The bottom bar has four tabs:

- **Downloads** — throughput instrument with a live waveform, per-link channel panel,
  filter chips (`All`, `Active`, `Queue`, `Done`), and the transfer list. Each task can be
  paused, resumed/retried, canceled, deleted, or opened when completed. Statuses are
  Queued, Probing, Downloading, Paused, Done, Failed, and Canceled.
- **Links** — live download and upload rates plus combined daily usage for Wi-Fi, mobile
  data and Ethernet (when connected or used today). Rates are sampled once a second while
  the tab is visible. The panel covers NetFusion downloads and Fusion Routing payloads;
  the Downloads tab continues to show download tasks alone. Links also includes Wi-Fi and
  cellular status and switches, the mobile-data consent flow,
  "Use this link" and "Cellular joins: BOOST / ALWAYS" controls, the Tune panel with
  per-link and global speed caps and the daily cellular budget, a short
  "How fusion works" explainer, and the reset-counters action.
- **Browser** — a minimal in-app WebView browser (address bar, back/forward/reload,
  loading strip). Direct file links are intercepted and offered to NetFusion through a
  confirmation dialog instead of being handed to the system browser.
- **Settings** — Interface (download notifications), Data (reset today's counters, downloads
  folder with the system folder picker and a reset-to-default action), Routing (Fusion Routing
  switch with a disclosure dialog and Android VPN consent, plus a "What it does and does not
  do" explainer), Privacy (summary and a link to the privacy policy), and About (app version
  and build info).

## How two links are used without a server

Android exposes every network as a separate `Network` with its own `SocketFactory`. A socket
created from `wifiNetwork.socketFactory` leaves over Wi-Fi even when the default route is
mobile data, and vice versa. NetFusion builds one OkHttp client per link with:

1. `socketFactory = network.socketFactory` — binds the socket file descriptor to that link,
2. a `Dns` that resolves through the same `Network` — otherwise lookups leak to the default
   link,
3. `Proxy.NO_PROXY` — the system proxy would re-route the request.

Cellular is different from Wi-Fi: Android normally tears mobile data down when Wi-Fi is the
default network. An outstanding `requestNetwork(TRANSPORT_CELLULAR)` keeps it alive. NetFusion
holds that request only while the user has enabled fusion, or while no Wi-Fi/Ethernet link
exists. It is released as soon as fusion is turned off, so the radio is not kept awake by
default.

### What this is not

One TCP or QUIC stream cannot span two networks without something in the middle. NetFusion
does not pretend otherwise and does not bond a single connection. It splits the *file*, which
is why each byte remains direct and no server is involved.

Consequences worth knowing:

- Hosts that ignore `Range` (answer `200` with the whole file) fall back to a normal
  single-link stream, which cannot be split or resumed.
- Hosts that compress on the fly are rejected with a clear error: a changing representation
  cannot be split or verified.
- Some carriers or phones refuse to keep both radios up; the app surfaces that instead of
  failing silently.
- Mobile data is metered. Fusion stays off until the user consents, and a daily budget can
  stop cellular use mid-transfer.
- Direct `http(s)` file links only. HLS/streaming capture, magnet links, and custom request
  headers are not supported.

### Fusion Routing (local VPN)

Fusion Routing is optional and separate from downloads. When switched on in Settings,
NetFusion establishes a local TUN interface (`10.111.0.2/32` and `fd00:111::2/128`,
MTU 1500) and excludes its own package, so downloads keep fusing both links outside the
tunnel. Other apps' IPv4 and IPv6 TCP connections are terminated in user space by a small TCP relay
and relayed through real sockets bound to the chosen Android `Network`; UDP is relayed per
5-tuple. The virtual resolvers (`10.111.0.53` and `fd00:111::53`) forward DNS to the
pinned link's DNS server over either family. If Android lists no usable resolver, the
fallback is `1.1.1.1` or, on IPv6-only links, `2606:4700:4700::1111`.

- **Per-app routing** — Settings → Routing → Choose apps lists apps with launcher entries.
  Search by name or package. **Include only** routes checked apps; **Exclude** lets checked
  apps bypass the tunnel. The default is Exclude with nothing checked, which routes all
  other apps. NetFusion always stays outside. Package names are saved locally and changes
  apply on the next routing start. If no included package can be added, startup stops
  with an error. Apps outside the tunnel bypass its caps, counters and mobile budget.
- **Link policy** — Cellular requires consent in both modes. BOOST (`Cellular joins: BOOST`,
  the default) uses Wi-Fi or Ethernet whenever a fixed link is usable, allowing cellular
  as a fallback. ALWAYS (`Cellular joins: ALWAYS`) makes every eligible link available.
  Per-link and global speed caps, the daily cellular budget, and today's counters apply to
  relayed traffic; the token buckets are shared with downloads.
- **Adaptive link selection** — on by default in Settings → Routing. New TCP and UDP flows
  favor eligible networks with shorter TCP connect times. The selector smooths observations
  from actual connections, penalizes connect timeouts, and expires a network's estimate
  after 60 seconds without feedback. It sends no probes and stores no timing history on
  disk. Selection weights are limited to a 4:1 ratio so slower links still get chances to
  recover. This affects connection counts, not byte shares, and may increase mobile usage
  in ALWAYS mode. With no fresh measurements or with the switch off, selection rotates evenly.
- **Setup failover** — if TCP binding or connection setup fails, Fusion Routing checks
  current policy again and can try one different eligible network. With a backup, the
  first TCP connect gets up to 5 seconds; both attempts share a 15-second connect budget.
  A single eligible network gets the full 15 seconds. UDP can retry socket setup once
  before the first datagram is queued. A failed destination alone never enables mobile
  fallback in BOOST while a fixed link remains eligible. No app data is replayed.
- **Flow pinning** — each established TCP connection or UDP 5-tuple is pinned to one link for its
  lifetime. If the pinned link is disabled, lost,
  loses cellular consent, or exhausts its budget, its flows are torn down (TCP sends a reset;
  UDP expires) and the app's next connection picks a healthy link.
- **Dual-stack routing** — Android's default routes determine which policy-approved
  links can carry a new connection or setup retry. In BOOST, an IPv4-only fixed link
  still keeps cellular on standby. If no approved IPv6 route exists, new IPv6 TCP and
  UDP flows receive an ICMPv6 unreachable so the app can try IPv4. NetFusion does not
  translate IPv6-only destinations to IPv4.
- **Lifecycle** — starting requires the disclosure dialog and Android's `VpnService.prepare`
  consent. The Settings switch shows a Starting state, and a foreground `specialUse`
  notification updates live as eligible links, cellular consent, BOOST standby, or the daily
  budget change; it also carries a Stop action. Stopping from the notification, the Settings
  switch, or Android's VPN revoke clears the preference and closes all flows. Start failures
  appear as a Routing fault panel with Try again and Dismiss actions. A stale saved preference
  from a killed process is cleared on launch because routing never auto-starts.

This is per-connection link selection, not stream bonding: one TCP or QUIC stream is never
split across both links, and there is no remote relay of any kind.

## Reliability model

- A sidecar journal records completed chunk indices and any straggler splits, saved roughly
  every three seconds, when a split is carved, and when a transfer pauses or ends, using an
  atomic write. Its pending output URI can point at a MediaStore item or a document in a
  chosen SAF folder; a process restart reattaches only when that document still exists at
  the expected size.
- Completed files stored under a chosen SAF folder open through a small read-only
  `ContentProvider` bridge that grants the viewer read access without exposing the tree.
- Pausing, process death, or the Android 15 foreground-service timeout leaves the task
  paused; resuming continues from the journal instead of restarting.
- After an interrupted or network-failed transfer, NetFusion auto-resumes when a usable link
  returns (same consent and budget rules apply). User-paused and system-paused tasks stay
  paused until resumed explicitly.
- On Android 8–14, a boot receiver starts the foreground service after a reboot and holds it
  for up to 60 seconds while a usable link comes up; interrupted tasks then auto-resume
  through the same consent and budget gates. Android 15+ forbids `BOOT_COMPLETED` receivers
  from launching `dataSync` foreground services, so the boot receiver is disabled there.
  Restored tasks still come back paused with auto-resume eligibility, and user-paused and
  system-paused tasks are never picked up.
- Chunks send `If-Range` with the stored validator, and each response's ETag/Last-Modified and
  total size are checked. If the remote file changes, partial state is removed and the task
  fails with a clear message rather than writing a corrupt file.
- Redirects are validated hop by hop using the same bound-network DNS: a redirect to a
  private, loopback, or link-local address, or an HTTPS-to-HTTP downgrade, is rejected.
- A link that fails three times is dropped and its chunks are retried elsewhere. Per-chunk
  failures are retried with a short back-off.
- A 45-second no-progress watchdog fails the task instead of hanging.
- Consent and budget gates are checked at probe, resume, dispatch, and every body read;
  concurrent workers reserve their byte allowance before reading.
- A foreground `dataSync` service (with a notification) keeps active transfers alive. If
  Android refuses the service start or the six-hour foreground budget runs out, running and
  queued tasks are paused with a reason instead of being killed mid-chunk.
- A single-stream fallback is not resumable. Pending output belongs to its task, so cleaning
  up a failed stream never deletes another task's same-named file.
- Settings and task state are persisted as `SharedPreferences` plus a Gson-written JSON file.
  Browser session headers live only in memory and are never written to task or journal JSON.

## Endgame and cost control

- **Straggler split** — when workers idle over an empty queue, the in-flight chunk with
  more than 2 MB left (and the most bytes remaining) is split at its progress midpoint and
  an idle worker fetches the tail, so a slow link cannot stretch the end of a run. The split
  is journaled, so resume keeps the same geometry.
- **Cellular boost lane** — with Wi-Fi available, cellular joins mid-transfer only after
  Wi-Fi stays under 2 MB/s for 10 s, and stands down once Wi-Fi holds above 4 MB/s for 15 s.
  Budget and speed caps still apply to it at all times. The Links tab has a
  "Cellular joins: BOOST / ALWAYS" toggle — ALWAYS fetches over both links from the first
  byte.
- **Cellular consent** — fusion is off by default and needs an explicit confirmation dialog
  that states it uses the data plan, keeps cellular alive under Wi-Fi, applies only to
  downloads started in NetFusion, and can be limited or turned off at any time.
- **Speed caps** — Wi-Fi, mobile-data, and global sliders, 0–50 MB/s (`UNLIMITED` at zero),
  enforced by token buckets inside the read loop. Each global and per-link bucket is shared
  across all active transfers in both ranged and single-stream downloads.
- **Daily cellular budget** — 0–20 GB (`NO LIMIT` at zero). Once reached, the cellular link
  is dropped from allocation and its in-flight reads stop; remaining work moves to other
  links.
- **Daily counters** — traffic is tracked per link. The background writer waits for a
  change before batching updates over five seconds, with a separate deadline for local
  midnight. Active downloads can flush sooner. Reset counters from Links or Settings.
- **Idle VPN flows** — TCP and UDP writers block until data arrives or the flow closes.
  UDP receivers use the remaining 60-second idle window instead of polling twice a second.
  The relay builds TCP and UDP replies directly in the final IP packet buffer. Each flow
  still uses dedicated threads. Battery and memory savings have not been measured on Android.

## Browser and session handoff

- The browser is a single-window WebView with JavaScript enabled, file/content access off,
  and mixed content blocked. Plain `http://` links are flagged in the UI and get an explicit
  cleartext warning before a download starts.
- When the browser intercepts a direct file download, the origin page's cookies, the WebView
  user agent, and a sanitized referrer are passed to the download through an in-memory
  request context.
- Cookies are sent only to the original origin. On cross-origin requests `Cookie`,
  `Authorization`, and `Referer` are stripped, and https referrers are not sent to http
  targets. Session headers are excluded from task and journal persistence.

## Permissions and privacy

Manifest permissions:

- `INTERNET` — fetch links directly from the host.
- `ACCESS_NETWORK_STATE` — enumerate Wi-Fi, cellular, and Ethernet networks and their
  capabilities.
- `CHANGE_NETWORK_STATE` — request that Android keeps mobile data up while fusion is on.
- `FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_DATA_SYNC`, and
  `FOREGROUND_SERVICE_SPECIAL_USE` — run active downloads and optional Fusion Routing as
  foreground services with notifications.
- User-granted Android VPN permission (`VpnService.prepare`, declared through
  `BIND_VPN_SERVICE` on `FusionVpnService`) — create the local tunnel only when Fusion
  Routing is switched on.
- `POST_NOTIFICATIONS` — show transfer progress, Fusion Routing status, and budget notices
  (Android 13+).
- `RECEIVE_BOOT_COMPLETED` — start the boot-resume service on Android 8–14; the receiver is
  disabled on Android 15+.

There is no storage permission: files are written through MediaStore on Android 10+ and into
app-specific storage on Android 8–9, or into the folder the user grants through Android's
Storage Access Framework picker. There is no account, analytics, or relay; the download
URL is sent only to the host that serves it. Auto backup is disabled
(`android:allowBackup="false"`). Cleartext HTTP is allowed because the app accepts `http://`
links, with the warning described above. Privacy policy:
<https://dzynova.pages.dev/privacy/netfusion>.

## Project layout

```
app/                 Compose UI, navigation, foreground DownloadService, BootReceiver,
                     FusionVpnService and the local `vpn` relay (dual-stack TCP/UDP packet
                     codec, RoutingPolicy, TcpFlow, UdpFlow, VpnForwarder), AppContainer,
                     DocumentProxyProvider, WebView browser, submission state machine
core/model/          DownloadTask, Chunk, LinkSnapshot, EngineState, lifecycle, pause reasons
core/net/            LinkProvider (per-network OkHttp clients, DNS, redirect guard),
                     TrafficLedger
core/download/       Probe, ChunkPlanner, journal, repository, DownloadStore, RateGate,
                     BoostController, DownloadEngine, SettingsStore, StorageLocation
gradle/              Gradle wrapper and its configuration
tools/               Icon generator and Play Store screenshot helper scripts (development only)
```

Manual dependency injection lives in `AppContainer`. The build deliberately has no KSP or
annotation processors.

## Build

Requires JDK 17 and the Android SDK with platform 36 (`compileSdk`/`targetSdk` 36,
`minSdk` 26). The project uses Gradle 8.11.1 (wrapper), Android Gradle Plugin 8.9.1,
Kotlin 2.2.20, Compose BOM 2025.01.00, OkHttp 4.12.0, Gson 2.11.0, and coroutines 1.10.1.

```bash
# Windows (PowerShell)
$env:JAVA_HOME="C:\Program Files\Android\Android Studio\jbr"
.\gradlew.bat :app:assembleDebug

# macOS / Linux
./gradlew :app:assembleDebug

# Unit tests (debug + release variants for Android modules)
.\gradlew.bat test

# Lint both variants
.\gradlew.bat :app:lintDebug :app:lintRelease

# Release builds (requires signing setup below)
.\gradlew.bat :app:assembleRelease :app:bundleRelease
```

Outputs:

- `app/build/outputs/apk/debug/app-debug.apk`
- `app/build/outputs/apk/release/app-release.apk`
- `app/build/outputs/bundle/release/app-release.aab`

The debug build uses application ID `com.dzynova.netfusion.debug` and a `-debug` version
suffix, so it can sit next to a release install.

Release builds are minified with R8 and use resource shrinking. Release signing reads
`keystore.properties` from the repo root (gitignored; keys `storeFile`, `storePassword`,
`keyAlias`, `keyPassword`), or a file passed with
`-Pnetfusion.signingProps=/path/to/file`. `storeFile` is resolved relative to the repo root,
and the keystore itself is gitignored. Release signing requires a configured keystore;
without one, Gradle cannot produce a signed release artifact.

## Status

Earlier Pixel 7 API 34 emulator checks (before v1.1.0):

- 40 MB range download completed with a matching MD5.
- Pause at 85%, resume, completion with matching MD5.
- Kill during transfer at 31%, relaunch (task restored as paused), resume, completion with
  matching MD5.
- Minified release APK (R8) completed the same 40 MB download with a matching MD5.
- UI review of all four screens in light and dark themes, consent and tuning states, add-link
  sheet, browser download confirmation, and 130% display type.

Automated checks for v1.1.0:

- 136 JUnit tests across 17 test suites (app 36, core/download 77, core/model 15, core/net
  8), run for both debug and release variants. Coverage includes chunk planning and split
  candidates, `Content-Range` parsing, probe behaviour (range support, 200 fallback, gzip
  rejection, 416, header parsing), journal round-trips and split restoration, chunk merge and
  rate gates, shared speed-limiter buckets, boost control, redirect guard, ledger flush and
  atomic budget charging, browser request context, media store resume, download regression
  scenarios (consent, budgets, global and per-link caps, validators, cancellation, stale
  counters, interrupted-task restore), parallel slot scheduling (concurrent transfers,
  three-slot limit, independent pause, shared global cap), submission state machine,
  download lifecycle (including boot-resume candidacy), Settings persistence, storage-folder
  labels, and Fusion Routing (IPv4 and IPv6 TCP/UDP parsing and checksums, MSS options,
  IPv6 fallback, virtual DNS, BOOST/ALWAYS/consent/budget link policy, notification status
  text for standby/budget/consent states, reset when no link is usable or a pinned link is
  lost, adaptive weighting, timeout recovery, stale samples, shared connect deadlines,
  withdrawn backups, idle UDP expiry, writer shutdown, and loopback TCP/UDP relay and setup failover).
- Offline lint: 0 errors and 9 warnings per variant (icon/resource suggestions, backup
  rules, SDK suggestions, a SAM-instance warning in `DownloadService`, and one KTX
  suggestion). Online dependency-update checks were excluded from this run.
- Release artifacts built and signed with the upload key; `apksigner verify` passes
  (APK Signature Scheme v2) and the AAB passes `jarsigner -verify`.

Not yet verified on physical hardware: real dual-radio handover on carrier networks,
OEM-specific background restrictions, parallel transfers under real network contention,
MediaStore behaviour across devices, boot auto-resume across an actual reboot (the receiver
and manifest gating are built, and restore/candidacy logic is unit-tested), custom-folder
downloads through the Storage Access Framework picker, the Android 15 foreground-service
timeout on a device (the handling is implemented and the code paths are covered by unit
tests), and Fusion Routing inside a real Android `VpnService` tunnel across real Wi-Fi and
cellular links (the packet codec, link policy, reset path, and loopback TCP/UDP relay are
unit-tested, and the service, manifest declaration, consent flow, and notification are
built but have not been exercised on hardware).

## Known limitations and roadmap

- **Fusion Routing (Beta)** — an optional local VPN in Settings. It captures IPv4 and IPv6 TCP and
  UDP according to the saved app selection. Apps without launcher entries cannot be
  selected individually. ICMP ping, fragmented packets and IPv6 extension headers are
  unsupported. Each flow is pinned to one link (no single-stream
  bonding), and flows on a lost or disabled link are reset so the app reconnects on a healthy
  link. Virtual DNS is proxied through the pinned link; apps that hard-code their own DNS server
  bypass the virtual resolver but still travel over the tunnel. Routing does not start at
  boot and is turned off whenever Android revokes VPN permission.
- **Custom folder support depends on the provider** — a chosen folder must expose seekable
  read/write document access for ranged chunks (local storage and SD cards do); cloud
  document providers may not support this. New downloads use the chosen folder, while
  existing files and active transfers keep their original destination.
- **Three parallel transfers** — up to three downloads run at once; additional downloads
  wait in the queue. Each active transfer has its own worker pool, while the links' speed
  caps, daily budget, and counters are shared across them.
- **Boot auto-resume is disabled on Android 15+** — Android forbids `BOOT_COMPLETED`
  receivers from launching `dataSync` foreground services, so the boot receiver is disabled
  on API 35+. On Android 8–14 it resumes interrupted transfers after reboot; restored tasks
  stay eligible for the existing connectivity auto-resume path on newer releases.
- **Session handoff is memory-only** — an authenticated task restored after process death may
  need to be resubmitted from the browser to restore its session.
- **Budget accounting** counts download body bytes and VPN payloads charged in both
  directions. Transport overhead, buffering and retransmissions can make carrier totals differ.
- **Android 8–9 storage** uses the app-specific directory because the shared Downloads folder
  is not writable there without legacy storage permissions.

### Phase 3 priorities

Per-app routing, live per-link statistics, adaptive link selection, setup failover,
idle worker and packet allocation improvements, and dual-stack forwarding are implemented
in v1.1.0. The signed APK is published. Android device and emulator verification
remains pending.

## Credits

Special thanks to the **Plexo team** for inspiring NetFusion.

## License

MIT — see [LICENSE](LICENSE).
