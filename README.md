# ZenTV

<p>
  <img alt="Platform" src="https://img.shields.io/badge/Android-7.0%2B%20(API%2024--36)-18181b?style=flat-square" />
  <img alt="Form Factors" src="https://img.shields.io/badge/Android%20TV%20%7C%20Phone%20%7C%20Tablet-d4af37?style=flat-square&labelColor=18181b" />
  <img alt="Protocols" src="https://img.shields.io/badge/Stalker%20Portal%20%7C%20Ministra%20%7C%20M3U8%20%7C%20HLS-18181b?style=flat-square" />
  <img alt="Player" src="https://img.shields.io/badge/Media3%20ExoPlayer-1.5.1-18181b?style=flat-square" />
  <img alt="Native Core" src="https://img.shields.io/badge/Rust-stalkerhek--engine%202.0-18181b?style=flat-square" />
  <img alt="ABIs" src="https://img.shields.io/badge/ABI-armeabi--v7a%20%7C%20arm64--v8a-18181b?style=flat-square" />
</p>

ZenTV is an Android TV, phone, and tablet IPTV player for STB Stalker Portal middleware (Ministra, MAG250, MAG254, MAG322, MAG420, MAG424), M3U and M3U8 playlists, live TV channels, movies (VOD), TV shows, series episodes, and daily live matches. It includes a local Stalkerhek HLS proxy (Rust native engine with a Kotlin fallback), background token handling, portal watchdog keep-alive, and direct Media3 ExoPlayer playback with an FFmpeg decoder.

## Contents

- [Architecture overview](#architecture-overview)
- [Core capabilities](#core-capabilities)
- [Stalker Portal, STB middleware, and keep-alive](#stalker-portal-stb-middleware-and-keep-alive)
- [Local Stalkerhek HLS proxy](#local-stalkerhek-hls-proxy)
- [VOD and shows token refresh](#vod-and-shows-token-refresh)
- [Live TV and media timing profile](#live-tv-and-media-timing-profile)
- [Playback controls, audio, and subtitles](#playback-controls-audio-and-subtitles)
- [Search, M3U import, and favorites](#search-m3u-import-and-favorites)
- [Build and CI pipeline](#build-and-ci-pipeline)
- [Configuration](#configuration)
- [Repository layout](#repository-layout)
- [Search topics and compatibility](#search-topics-and-compatibility)

## Architecture overview

Live TV and on-demand media take different paths through the app. Stalker live channels can route through the local Stalkerhek HLS proxy into `ZeroStreamEngine` for HTTP keep-alive, link TTL renewal, and MPEG-TS segment handling. Movies and TV shows open directly in `VodExoPlayerEngine` on Media3 ExoPlayer, wrapping the HTTP data source in `TokenRefreshingHttpDataSource` when a portal returns short-lived tokens.

```mermaid
flowchart TB
    subgraph Sources["Content sources"]
        S1["Stalker Portal / Ministra (MAC + STB)"]
        S2["M3U / M3U8 links and local files"]
        S3["Live matches (Default / beIN SPORTS 1-9)"]
    end

    subgraph Data["Client and storage layer"]
        C1["StalkerPortalClient (MAG250-MAG424)"]
        C2["M3uParser (streaming parser)"]
        DB["SQLite + FTS4 + Paging 3"]
        SM["SearchMatcher (Latin, Turkish, Arabic)"]
    end

    subgraph LivePath["Live TV path"]
        P1["StalkerHlsProxyManager"]
        P2["Rust libstalkerhek_engine.so (tokio + axum)"]
        P3["Kotlin localhost HLS fallback"]
        E1["ZeroStreamEngine (watchdog + cookie jar)"]
    end

    subgraph VodPath["Movies and shows path"]
        T1["TokenRefreshingHttpDataSource"]
        E2["VodExoPlayerEngine (direct Media3)"]
    end

    subgraph Output["Rendering and decoding"]
        M3["Media3 ExoPlayer 1.5.1 + Jellyfin FFmpeg 1.5.0+1"]
        UI["TV D-pad HUD and mobile gesture player"]
        EXT["Optional external video player"]
    end

    S1 --> C1
    S2 --> C2
    S3 --> E1
    C2 --> DB
    DB --> SM
    C1 --> P1
    P1 --> P2
    P1 --> P3
    P2 --> E1
    P3 --> E1
    C1 --> T1
    T1 --> E2
    DB --> E1
    DB --> E2
    E1 --> M3
    E2 --> M3
    M3 --> UI
    C1 -.-> EXT
    DB -.-> EXT
```

## Core capabilities

| Area | Implementation |
| --- | --- |
| STB and Stalker Portal | MAC-based handshake, `get_profile`, host-scoped session cookies, SHA-256 derived serial number and device IDs, and device profiles for `MAG420` (default), `MAG424`, `MAG322`, `MAG254`, and `MAG250` with automatic fallback order. |
| Local HLS proxy (Stalkerhek) | Optional `libstalkerhek_engine.so` Rust core (`tokio`, `axum`, `reqwest` with `rustls-tls`) paired with a pure-Kotlin localhost server supporting `/live/<id>/index.m3u8`, `sub.m3u8`, `seg/<n>.ts`, and `res`. |
| Token handling and keep-alive | Watchdog heartbeat pings (10-120s range, 25s default) for Stalker portals, monotonic playback session sequencing, link TTL checks (180s HLS, 45s raw media), and silent VOD byte-range token refresh. |
| Live TV engine | `ZeroStreamEngine` on Media3 1.5.1 with OkHttp, a 7.5s channel open timeout, 400ms watchdog polling, background refresh hooks, host-scoped cookie storage, silent audio detection, broadcast volume normalization, and auto frame rate support. |
| Movies and TV shows engine | `VodExoPlayerEngine` running Media3 1.5.1 directly without a loopback proxy or `libmpv`, with decoder fallback, 15-20s capped pre-buffering, and surface-safe release order. |
| Playlists and search | Streaming `M3uParser` for 40k-1M channel lists on low-RAM TV sticks, SQLite storage with FTS4 and Paging 3, plus fuzzy typo-tolerant search across Latin, Turkish, and Arabic text. |
| Audio and subtitles | Audio language priority orders Turkish (`tr`), Arabic (`ar`), English (`en`), then remaining languages. Subtitles start off by default, use Space Grotesk Bold and Cairo Bold, and support SRT, WebVTT, ASS/SSA, TTML, and bitmap track detection. |
| TV and mobile controls | TV D-pad seeking starts at 30s per tap and ramps smoothly while held, independent of Android animation scale (0x, 0.5x, 1.0x). Mobile removes 10s buttons in favor of double-tap seek. Horizontal focus follows visual left-to-right coordinates in both LTR and RTL locales. |
| Favorites and matches | Custom favorite categories with preset and hex colors, channel renaming, logo URL editing, stream URL editing, move-between-categories menu, and daily match listings supporting Default and beIN SPORTS sources. |
| Diagnostics | Standard build (`com.zen.tv`) and error-only log edition (`com.zen.tv.log`) built via `-PzenLog=true`. |

## Stalker Portal, STB middleware, and keep-alive

`StalkerPortalClient` speaks Stalker and Ministra middleware APIs over HTTP and HTTPS. It normalizes MAC addresses to `XX:XX:XX:XX:XX:XX`, derives consistent serial numbers and device identifiers with SHA-256, and selects an STB profile matching the portal expectation.

| Profile | User-Agent rev | Firmware / API image | Portal version string |
| --- | --- | --- | --- |
| `MAG420` (default) | ver 7, rev 572 | `2.20.05-420-Generic` (API 343 / 146) | `5.5.0` |
| `MAG424` | ver 7, rev 572 | `2.20.05-424` (API 343 / 146) | `5.5.0` |
| `MAG322` | ver 4, rev 2721 | `0.2.18-r23-pub-322` (API 343 / 146) | `5.5.0` |
| `MAG254` | ver 4, rev 2721 | `0.2.18-r23-pub-254` (API 328 / 134) | `5.5.0` |
| `MAG250` | ver 2, rev 250 | `0.2.18-r14-pub-250` (API 328 / 134) | `5.1.0` |

Concurrent token refreshes inside a portal session share a per-portal lock so watchdog pings and playback recovery threads never overwrite a newer token with an older one. Each channel switch increments a monotonic playback sequence counter, stopping a delayed cleanup call from killing the next channel on single-connection accounts.

```mermaid
sequenceDiagram
    autonumber
    participant UI as PlayerActivity
    participant Client as StalkerPortalClient
    participant Portal as Stalker / Ministra Portal
    participant Proxy as StalkerHlsProxyManager
    participant CDN as Stream Origin / CDN
    participant Exo as ZeroStreamEngine

    UI->>Client: Handshake + get_profile (MAC, STB profile)
    Client->>Portal: Request token and session cookies
    Portal-->>Client: token, cookies, watchdog_timeout (10-120s)
    UI->>Client: Resolve live TV channel cmd
    Client->>Portal: create_link
    Portal-->>Client: Stream URL + short-lived play_token
    UI->>Proxy: Register session (Rust core or Kotlin fallback)
    Proxy-->>UI: http://127.0.0.1:<port>/live/<sid>/index.m3u8
    UI->>Exo: Open local HLS proxy URL
    Exo->>Proxy: GET index.m3u8 / seg/N.ts
    Proxy->>CDN: HTTP/1.1 keep-alive, Accept-Encoding: identity
    Note over Proxy,CDN: Cross-origin redirects drop portal Cookie, Referer, and Auth headers
    CDN-->>Proxy: MPEG-TS / HLS segments
    Proxy-->>Exo: PAT/PMT/IDR-aligned TS segments
    loop Every watchdog interval (default 25s)
        Client->>Portal: Watchdog heartbeat keep-alive
        Portal-->>Client: Session stays active
    end
```

## Local Stalkerhek HLS proxy

`StalkerHlsProxyManager` ports Stalkerhek proxy behavior (`hls/`, `proxy/`, `stalker/`) into ZenTV. When `libstalkerhek_engine.so` is present, JNI calls in `com.stalkerhek.tv.engine.RustEngineBridge` drive the Rust `tokio` and `axum` server (compiled with `rustls-tls` and DoH DNS support in `rust-core/src/dns.rs`). If the native library is absent or unavailable, ZenTV switches to its Kotlin `LocalFallbackHlsServer` on `127.0.0.1`.

Proxy safeguards applied on live TV streams:

- Separates response-header and playlist timeouts (35s) from long-lived streaming reads with HTTP/1.1 keep-alive (45s).
- Sends `Accept-Encoding: identity` so upstream proxies do not compress raw MPEG-TS bytes.
- Handles cross-origin redirects manually and drops portal `Referer`, `Cookie`, and `Authorization` headers before contacting third-party CDNs.
- Stops the prior session before probing the next channel so single-connection IPTV servers avoid returning HTTP `509`.
- Backs off on HTTP `509` responses with a base delay of 1.5s multiplied by consecutive hits (capped at 3x).
- Validates cached links against a 180s TTL for upstream HLS playlists and a 45s TTL for raw media streams, cleaning up idle sessions after 120s.
- Segments raw MPEG-TS streams on PAT, PMT, and IDR boundaries for Media3 HLS playback.

Users can toggle Stalkerhek and Full HLS mode independently in Settings.

## VOD and shows token refresh

Movies and TV series bypass the local proxy and run directly inside Media3 via `VodExoPlayerEngine`. Short-lived URLs (such as `/play/movie.php?...&play_token=...`) pass through `TokenRefreshingHttpDataSource` on Media3's loader thread.

When a token expires mid-movie or during a seek to an unbuffered timestamp, `TokenRefreshingHttpDataSource` refreshes the URL and reopens the connection with an HTTP byte-range request at the exact unread byte offset. Video decoders stay attached and no player reset runs.

```mermaid
stateDiagram-v2
    [*] --> OpenStream
    OpenStream --> ReadingBytes: HTTP 200 / 206 (store Content-Range total)
    OpenStream --> HandleFailure: IOException or expiry status
    ReadingBytes --> ReadingBytes: Read chunk and advance byte offset
    ReadingBytes --> PrematureEOF: Socket ended before total length
    ReadingBytes --> HandleFailure: Connection reset or timeout
    ReadingBytes --> Completed: Genuine EOF at total length
    PrematureEOF --> CoalesceRefresh
    HandleFailure --> CoalesceRefresh: Code in 401/403/404/410/456/458/461/462/408/429/500/502-504
    CoalesceRefresh --> OpenStream: Reuse newer tokenGeneration or call tokenRefresher
    CoalesceRefresh --> Failed: Refresh unavailable or max attempts (4) reached
    Completed --> [*]
    Failed --> [*]
```

Key design choices in `TokenRefreshingHttpDataSource` and `VodExoPlayerEngine`:

- Pre-buffering stays capped between 15s (`VOD_MIN_BUFFER_MS`) and 20s (`VOD_MAX_BUFFER_MS`) ahead of playback with zero back-buffer so background refreshes do not waste bandwidth or delay seeks to distant positions.
- Resolved post-redirect CDN URLs are cached for the current `tokenGeneration`, preventing normal seeks inside an active window from burning single-use `play_token` values.
- A synchronized monotonic `tokenGeneration` counter coalesces concurrent refresh calls from parallel reader requests.
- `VodExoPlayerEngine.release()` sets `playWhenReady = false`, calls `stop()`, and calls `clearVideoSurface()` before `release()` to prevent `MediaCodec.release cancelBuffer: BufferQueue has no connected producer` errors.

## Live TV and media timing profile

These timings come directly from constants in `PlayerActivity`, `ZeroStreamEngine`, `VodExoPlayerEngine`, `TokenRefreshingHttpDataSource`, `StalkerPortalClient`, and `StalkerHlsProxyManager`.

```mermaid
xychart-beta
    title "Configured Timeouts, Buffers, and TTL Windows (seconds)"
    x-axis ["Start buf", "Stall trigger", "Max stall", "Open limit", "VOD conn", "VOD min buf", "VOD max buf", "Watchdog", "Media TTL"]
    y-axis "Seconds" 0 --> 50
    bar [2, 2, 3.5, 7.5, 8, 15, 20, 25, 45]
```

| Constant | Value | Component |
| --- | --- | --- |
| `VOD_PLAYBACK_START_BUFFER_MS` | 2.0s | `VodExoPlayerEngine` |
| `VOD_PLAYBACK_REBUFFER_MS` | 3.0s | `VodExoPlayerEngine` |
| `DEAD_BUFFERING_STALL_MS` | 2.0s | `ZeroStreamEngine` |
| `MAX_BUFFERING_STALL_MS` | 3.5s | `ZeroStreamEngine` |
| `CHANNEL_OPEN_TIMEOUT_MS` | 7.5s | `PlayerActivity` |
| `DEFAULT_CONNECT_TIMEOUT_MS` | 8.0s | `TokenRefreshingHttpDataSource` |
| `DEFAULT_READ_TIMEOUT_MS` | 15.0s | `TokenRefreshingHttpDataSource` |
| `VOD_MIN_BUFFER_MS` / `VOD_MAX_BUFFER_MS` | 15.0s / 20.0s | `VodExoPlayerEngine` |
| `DEFAULT_WATCHDOG_TIMEOUT_SEC` | 25s (10-120s clamped) | `StalkerPortalClient` |
| `MEDIA_LINK_TTL_MS` | 45s | `StalkerHlsProxyManager` |
| `IDLE_SESSION_TIMEOUT_MS` | 120s | `StalkerHlsProxyManager` |
| `HLS_LINK_TTL_MS` | 180s | `StalkerHlsProxyManager` |

## Playback controls, audio, and subtitles

### Progressive TV D-pad seek

Media3's `DefaultTimeBar` defaults to jumping `duration / 20` per key press, which overshoots on long movies and shows. ZenTV overrides `DefaultTimeBar` key handling with a fixed 30s base step and a wall-clock ramp measured via `SystemClock.elapsedRealtime()`. System animator scale settings (0x, 0.5x, 1.0x) do not affect seek speed or step size.

```mermaid
xychart-beta
    title "TV D-pad Seek Step by Remote Hold Duration"
    x-axis ["0.0s tap", "0.9s hold", "2.0s hold", "3.5s hold", "5.5s+ cap"]
    y-axis "Jump per step (seconds)" 0 --> 135
    line [30, 45, 60, 90, 120]
    bar [30, 45, 60, 90, 120]
```

Releasing the D-pad button resets the ramp session and dispatches any pending coalesced seek immediately. On phones and tablets, the 10s rewind and forward buttons stay hidden because double-tapping the left or right side of the video already seeks 10 seconds.

### Navigation and RTL safety

`android:supportsRtl="true"` mirrors layouts in Arabic and other RTL locales, which causes static XML `nextFocusLeft` and `nextFocusRight` attributes to invert direction. Dialog button rows, source menus, the favorite options menus, the match player header, and the main top bar wire horizontal focus dynamically through `FocusUtils.wireVisualHorizontalRow` and layout-direction checks based on visual screen position. Scrollbars are disabled across dialogs, track pickers, and browsing lists.

### Audio tracks and subtitles

- Audio track sorting and Media3 track preferences prioritize Turkish (`tr`), then Arabic (`ar`), then English (`en`), then all other languages.
- Subtitles default to off across every video player mode.
- Both portrait phone subtitles and landscape/TV subtitles share static `Space Grotesk` (Regular and Bold, including Turkish characters such as `ğ`, `Ğ`, `ş`, `Ş`, `ı`, `İ`) with `Cairo Bold` for Arabic text.
- Landscape and TV subtitles use a sharp black outline (`EDGE_TYPE_OUTLINE`) on a transparent background. Portrait phone subtitles sit directly beneath the centered video frame when vertical space permits, falling back inside the frame on tall videos.
- Track picker menus cap their maximum height and scroll vertically without clipping off-screen.

## Search, M3U import, and favorites

`M3uParser.parseStreamingRaw` parses large `.m3u` and `.m3u8` files in a streaming pass without materializing full channel lists in memory, preventing out-of-memory errors on low-RAM TV boxes when loading 40k to 1M entries. Channels persist in SQLite and load through Paging 3 (`ChannelPagingSource`).

`SearchMatcher` provides:

- Case and diacritic folding for Latin (`é`, `ñ`, `ß`, `ø`, `ł`, `æ`, `œ`), Turkish (`I/ı`, `İ/i`, `ş`, `ç`, `ğ`, `ü`, `ö`), and Arabic letter forms and harakat (`أ/إ/آ/ٱ` to `ا`, `ى/ی` to `ي`, `ة` to `ه`, `ؤ` to `و`, `ئ` to `ي`, `ک` to `ك`).
- Arbitrary mid-word substring matching (`"yzw"` finds `"xyzw abcd"`).
- Multi-token Damerau-Levenshtein typo tolerance and adjacent character transpositions (`"beni"` finds `"bein"`).
- A 64-bit character-set bitmask pre-filter to skip non-matching rows during large scans.

Favorites support custom categories with preset and hex colors, channel renaming, moving items across categories, custom image URLs, and stream URL edits.

## Build and CI pipeline

Both Android APKs build from the same Gradle project using GitHub Actions (`.github/workflows/sign.yml` and `.github/workflows/buildlog.yml`).

```mermaid
flowchart LR
    R1["rust-core (Cargo + cargo-ndk)"] --> R2["libstalkerhek_engine.so (armeabi-v7a, arm64-v8a)"]
    R2 --> C1["Actions cache (hash of rust-core)"]
    C1 --> G1["Gradle assembleRelease (R8 minify + shrinkResources)"]
    G1 --> A1["Signed ZenTV APK (com.zen.tv)"]
    G1 --> A2["Signed ZenTV LOG APK (com.zen.tv.log, -PzenLog=true)"]
```

### Local Gradle commands

Compile the standard APK:

```bash
./gradlew :app:assembleDebug
```

Compile the release APK (requires signing environment variables `KEYSTORE_PATH`, `STORE_PASSWORD`, and `KEY_PASSWORD`):

```bash
./gradlew :app:assembleRelease
```

Compile the error-only diagnostic log edition (`com.zen.tv.log`):

```bash
./gradlew :app:assembleRelease -PzenLog=true
```

Run JVM and Robolectric unit tests:

```bash
./gradlew :app:testDebugUnitTest
```

### Optional Rust native engine build

`rust-core` targets Android API 24 on `armeabi-v7a` and `arm64-v8a`. Install `cargo-ndk` and the Android NDK, then run:

```bash
cd rust-core
cargo ndk -t arm64-v8a --platform 24 -o ../app/src/main/jniLibs -- build --lib --release --features android
cargo ndk -t armeabi-v7a --platform 24 -o ../app/src/main/jniLibs -- build --lib --release --features android
```

If `libstalkerhek_engine.so` is not bundled, ZenTV runs live TV proxying on the built-in Kotlin localhost HLS server with no extra setup.

## Configuration

| Item | Details |
| --- | --- |
| Minimum Android | Android 7.0 (API 24), target API 36, compile API 36.1 |
| Supported ABIs | `armeabi-v7a`, `arm64-v8a` |
| Stalker Portal input | Base portal URL (for example `http://portal.example.com/c/`), MAC address (`00:1A:79:XX:XX:XX`), and optional STB model |
| M3U / M3U8 input | Remote HTTP/HTTPS URL or local `.m3u` / `.m3u8` file selected via the file picker |
| Secrets | Optional third-party keys use `.env` and `.env.example` via the Secrets Gradle Plugin; never commit live portal credentials or MAC addresses |
| Log edition | `ZenLogRecorder` in `com.zen.tv.log` captures error logs only (warnings are filtered out) |

## Repository layout

```text
.
├── app/
│   ├── build.gradle.kts              # AGP 9.1.1, Media3 1.5.1, FFmpeg decoder, zenLog flag
│   └── src/
│       ├── main/java/com/example/
│       │   ├── data/
│       │   │   ├── db/               # SQLite, FTS4, Paging 3 channel source
│       │   │   ├── matches/          # Match schedule and beIN SPORTS resolver
│       │   │   ├── parser/           # Streaming M3U / M3U8 parser
│       │   │   ├── search/           # Latin / Turkish / Arabic fuzzy matcher
│       │   │   └── stalker/          # StalkerPortalClient and STB profiles
│       │   ├── diagnostics/          # ZenLogRecorder (errors only)
│       │   ├── player/               # ZeroStreamEngine, VodExoPlayerEngine,
│       │   │                         # StalkerHlsProxyManager, TokenRefreshingHttpDataSource
│       │   └── ui/                   # TV/mobile adapters, dialogs, RTL-safe FocusUtils
│       ├── main/java/com/stalkerhek/ # JNI bridge to libstalkerhek_engine.so
│       └── test/                     # JUnit and Robolectric test suite
├── rust-core/
│   ├── Cargo.toml                    # stalkerhek-engine 2.0.0 (tokio, axum, reqwest, rustls)
│   └── src/                          # dns, hls, live_hls, mag, proxy, stalker, jni_bridge
└── .github/workflows/                # Signed release APK and ZenTV LOG APK CI workflows
```

## Search topics and compatibility

ZenTV supports IPTV playback across Android TV, Google TV boxes, TV sticks, phones, and tablets. Relevant protocol and technical topics include: STB, Stalker Portal, Stalker middleware, Ministra TV platform, Infomir MAG250, MAG254, MAG322, MAG420, MAG424, MAC address portal login, STB handshake, `get_profile`, watchdog heartbeat, keep-alive, Stalkerhek, local HLS proxy, localhost proxy, MPEG-TS segmenter, HTTP 509 backoff, link TTL, DoH DNS, Rust JNI engine, M3U player, M3U8 playlist parser, live TV channels, VOD movies, TV shows, series episodes, live sports matches, beIN SPORTS, short-lived `play_token`, token handling, silent token refresh, byte-range resume, premature EOF recovery, Media3 ExoPlayer, OkHttp, FFmpeg decoder, SRT/VTT/ASS/SSA/TTML subtitles, Turkish/Arabic/English audio priority, RTL D-pad navigation, SQLite FTS4, and Paging 3.
