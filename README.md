# NetFusion

An Android download manager that splits one file across Wi-Fi and mobile data at the same
time. No account, no backend, no relay — every byte travels directly between the phone and
the host that serves the file.

## What it does

- Paste or share a direct `http(s)` file link.
- NetFusion probes the URL with a `Range: bytes=0-0` request, learns the real size, and
  cuts the file into chunks (1–8 MB depending on size).
- Per-link workers pull chunks from a shared queue, so the faster link naturally takes more
  work. Up to 6 workers total, at most 4 per link.
- Progress, per-link share, and live speed are shown while the transfer runs.
- Completed files land in the shared Downloads folder under `Download/NetFusion/<category>`
  and open through the system viewer; no storage permission is requested. On Android 10+ the
  transfer writes directly into a pending MediaStore item that is published on completion;
  below Android 10 files stay in the app-specific directory (the shared folder is not
  writable there without legacy permissions).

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

- Hosts that ignore `Range` or gzip on the fly fall back to a normal single-link download.
- Some carriers or phones refuse to keep both radios up; the app surfaces that instead of
  failing silently.
- Mobile data is metered. Fusion stays off until the user consents, and a daily budget can
  stop cellular use mid-transfer.

## Cost guardrails

- Cellular assist is off by default and requires an explicit confirmation dialog.
- Per-link speed caps and a global cap (token buckets applied inside the read loop).
- A cellular daily budget; once reached, the link is dropped from allocation.
- Per-link counters persisted daily, with a reset action.

## Project layout

```
app/                 Compose UI, navigation, foreground service, DI container
core/model/          DownloadTask, Chunk, LinkSnapshot, EngineState
core/net/            LinkProvider (per-network OkHttp clients), TrafficLedger
core/download/       Probe, ChunkPlanner, journal, repository, RateGate, DownloadEngine
```

Manual dependency injection lives in `AppContainer`; settings and task state are persisted
with `SharedPreferences` and a Gson-written JSON file, which keeps the build free of KSP and
annotation processors.

## Build

Requires JDK 17 and the Android SDK with platform 35.

```bash
# Windows (PowerShell)
$env:JAVA_HOME="C:\Program Files\Eclipse Adoptium\jdk-17.0.19.10-hotspot"
.\gradlew.bat :app:assembleDebug

# Unit tests
.\gradlew.bat test

# Play Store bundle (unsigned; sign with your own upload key)
.\gradlew.bat :app:bundleRelease
```

Outputs:

- `app/build/outputs/apk/debug/app-debug.apk`
- `app/build/outputs/bundle/release/app-release.aab`

The debug build uses application ID `com.dzynova.netfusion.debug` so it can sit next to a
release install.

## Reliability model

- A sidecar journal records completed chunk indices every few seconds.
- Pausing, process death, or the Android 15 foreground-service timeout leaves the task
  paused; resuming continues from the journal instead of restarting.
- ETag/Last-Modified and total size are checked per chunk; if the remote file changes the
  task fails with a clear message rather than writing a corrupt file.
- A link that fails three times is dropped and its chunks are retried elsewhere.
- A 45-second no-progress watchdog fails the task instead of hanging.

## Endgame and cost control

- Straggler split: when workers idle over an empty queue, the in-flight chunk with the most
  bytes left is split at its progress midpoint and an idle worker fetches the tail, so a
  slow link cannot stretch the end of a run. The split is journaled, so resume keeps the
  same geometry.
- Cellular is a boost lane by default: with Wi-Fi available it joins mid-transfer only
  after Wi-Fi stays under 2 MB/s for 10 s, and stands down once Wi-Fi holds above 4 MB/s
  for 15 s. Budget and speed caps still apply to it at all times. The Links tab has a
  "Cellular joins: BOOST / ALWAYS" toggle — ALWAYS restores fetching from both links
  from the first byte.

## Settings

- Download notifications
- Reset daily counters
- Storage location
- Privacy summary
- **Fusion Routing (Beta)** — a disabled placeholder. A future version may add an optional
  local `VpnService` that picks a link per connection for other apps. It is not built yet,
  is off by default, and would require the system VPN consent prompt. Downloads are fully
  functional without it.

## Status

Verified on a Pixel 7 API 34 emulator:

- 40 MB range download completed with a matching MD5.
- Pause at 85%, resume, completion with matching MD5.
- Kill during transfer at 31%, relaunch (task restored as paused), resume, completion with
  matching MD5.
- Minified release APK (R8) completed the same 40 MB download with a matching MD5.
- 17 unit tests for chunk planning, `Content-Range` parsing, journal round-trips, and probe
  behaviour (range support, whole-file fallback, gzip rejection).
