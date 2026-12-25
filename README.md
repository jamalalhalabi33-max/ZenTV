# ZenTV

<p>
  <img alt="Android" src="https://img.shields.io/badge/Android-7.0%2B%20(API%2024--36)-18181b?style=flat-square" />
  <img alt="Targets" src="https://img.shields.io/badge/Android%20TV%20%7C%20Phone%20%7C%20Tablet-d4af37?style=flat-square&labelColor=18181b" />
  <img alt="Protocols" src="https://img.shields.io/badge/Stalker%20Portal%20%7C%20Ministra%20%7C%20M3U8%20%7C%20HLS-18181b?style=flat-square" />
  <img alt="Player" src="https://img.shields.io/badge/Media3%20ExoPlayer-1.5.1-18181b?style=flat-square" />
  <img alt="Proxy" src="https://img.shields.io/badge/Rust-stalkerhek--engine%202.0-18181b?style=flat-square" />
</p>

ZenTV is an Android TV, phone, and tablet IPTV player for STB Stalker Portal middleware (Ministra, MAG250 to MAG424), M3U and M3U8 playlists, live TV channels, movies, and shows. It pairs Media3 ExoPlayer and an FFmpeg decoder with a local Stalkerhek HLS proxy (Rust core with a Kotlin fallback), portal watchdog keep-alive, and background token refresh for short-lived stream URLs.

## Architecture

Live TV channels and on-demand streams take separate paths. Live Stalker streams can route through the local Stalkerhek HLS proxy for HTTP keep-alive, link TTL renewal, and MPEG-TS segmentation. Movies and shows play directly in Media3 ExoPlayer with a background token refresher when the provider issues short-lived tokens.

```mermaid
graph TD
    subgraph Sources [Sources]
        S1[Stalker Portal and Ministra]
        S2[M3U and M3U8 playlists]
        S3[Live match feeds]
    end

    subgraph Core [Client and storage]
        C1[Stalker portal client]
        C2[Streaming M3U parser]
        DB[SQLite FTS4 and Paging 3]
    end

    subgraph Live [Live TV path]
        P1[Local Stalkerhek HLS proxy]
        P2[Rust engine or Kotlin fallback]
        E1[Built-in live TV player]
    end

    subgraph Vod [Movies and shows path]
        T1[Background token refresher]
        E2[Built-in movies and shows player]
    end

    subgraph Out [Playback]
        M3[Media3 ExoPlayer and FFmpeg]
        EXT[Optional external player]
    end

    S1 --> C1
    S2 --> C2
    S3 --> E1
    C2 --> DB
    C1 --> P1
    P1 --> P2
    P2 --> E1
    C1 --> T1
    T1 --> E2
    DB --> E1
    DB --> E2
    E1 --> M3
    E2 --> M3
    C1 -.-> EXT
    DB -.-> EXT
```

## Stalker Portal, STB middleware, and keep-alive

The portal client handles Stalker and Ministra HTTP/HTTPS handshakes, `get_profile`, host-scoped session cookies, and SHA-256 derived serial and device IDs from normalized MAC addresses.

| STB profile | User-Agent rev | Firmware / API image | Portal version |
| --- | --- | --- | --- |
| `MAG420` (default) | ver 7, rev 572 | `2.20.05-420-Generic` (API 343 / 146) | `5.5.0` |
| `MAG424` | ver 7, rev 572 | `2.20.05-424` (API 343 / 146) | `5.5.0` |
| `MAG322` | ver 4, rev 2721 | `0.2.18-r23-pub-322` (API 343 / 146) | `5.5.0` |
| `MAG254` | ver 4, rev 2721 | `0.2.18-r23-pub-254` (API 328 / 134) | `5.5.0` |
| `MAG250` | ver 2, rev 250 | `0.2.18-r14-pub-250` (API 328 / 134) | `5.1.0` |

A per-portal lock serializes token refreshes so watchdog pings and playback recovery never overwrite a newer token with an older one. Channel switches bump a monotonic playback counter so delayed stop pings do not drop the next channel on single-connection accounts.

```mermaid
sequenceDiagram
    autonumber
    participant UI as Player UI
    participant Client as Portal client
    participant Portal as Stalker or Ministra portal
    participant Proxy as Local HLS proxy
    participant CDN as Origin or CDN
    participant Player as Built-in live TV player

    UI->>Client: Handshake and get_profile
    Client->>Portal: MAC and STB profile
    Portal-->>Client: Token, cookies, watchdog timeout (10 to 120s)
    UI->>Client: Request live channel
    Client->>Portal: create_link
    Portal-->>Client: Stream URL and play_token
    UI->>Proxy: Register live session
    Proxy-->>UI: Local proxy playlist URL on 127.0.0.1
    UI->>Player: Open local HLS playlist
    Player->>Proxy: Fetch playlist and segments
    Proxy->>CDN: HTTP/1.1 keep-alive with identity encoding
    Note over Proxy,CDN: Cross-origin redirects drop portal Cookie, Referer, and Auth headers
    CDN-->>Proxy: MPEG-TS or HLS stream
    Proxy-->>Player: PAT, PMT, and IDR aligned TS segments
    loop Every watchdog interval (default 25s)
        Client->>Portal: Watchdog heartbeat keep-alive
        Portal-->>Client: Session remains active
    end
```

## Local Stalkerhek HLS proxy

The proxy ports [stalkerhek](https://github.com/kidpoleon/stalkerhek) behavior (`hls/`, `proxy/`, `stalker/`). When `libstalkerhek_engine.so` is bundled, JNI calls run the Rust `tokio` and `axum` server (`rustls-tls` plus DoH DNS support). Without the native library, live proxying falls back to the built-in Kotlin server on `127.0.0.1`.

- Splits header and playlist timeouts (35s) from long-lived streaming reads with HTTP/1.1 keep-alive (45s).
- Sends `Accept-Encoding: identity` to avoid upstream compression on MPEG-TS bytes.
- Follows cross-origin redirects manually and strips portal `Referer`, `Cookie`, and `Authorization` headers before hitting third-party CDNs.
- Stops the prior session before probing the next channel to avoid HTTP `509` on single-connection servers, and backs off on `509` responses (1.5s base, capped at 3x).
- Validates cached links against a 180s HLS TTL and 45s raw media TTL, expiring idle sessions after 120s.
- Segments raw MPEG-TS streams on PAT, PMT, and IDR boundaries for Media3 HLS playback.

Stalkerhek proxying and Full HLS mode can be toggled in Settings.

## Token refresh for movies and shows

Movies and shows skip the loopback proxy and open directly in Media3 ExoPlayer. Short-lived URLs (for example `/play/movie.php?...&play_token=...`) go through a background token refresher running on Media3's loader thread.

When a token expires mid-playback or on a seek into an unbuffered range, the refresher requests a fresh URL and reopens the socket with a byte-range request at the next unread byte. Decoders stay attached without resetting the player.

```mermaid
stateDiagram-v2
    [*] --> OpenStream
    OpenStream --> ReadingBytes : HTTP 200 or 206
    OpenStream --> HandleFailure : Network or expiry error
    ReadingBytes --> ReadingBytes : Advance byte offset
    ReadingBytes --> PrematureEOF : Ended before total length
    ReadingBytes --> HandleFailure : Reset or timeout
    ReadingBytes --> Completed : Full length reached
    PrematureEOF --> RefreshToken
    HandleFailure --> RefreshToken : Recoverable HTTP status
    RefreshToken --> OpenStream : New token ready
    RefreshToken --> Failed : Max 4 attempts reached
    Completed --> [*]
    Failed --> [*]
```

Handled HTTP status codes: `401`, `403`, `404`, `410`, `456`, `458`, `461`, `462`, `408`, `429`, `500`, `502`, `503`, `504`.

- Pre-buffering stays capped at 15s to 20s ahead of playback with no back-buffer so background refreshes do not waste bandwidth or stall distant seeks.
- Post-redirect CDN URLs are cached for the active token generation so seeks inside a valid window do not consume single-use `play_token` values.
- A monotonic generation counter coalesces concurrent refresh calls from parallel reads.
- On exit, playback pauses, stops, and clears the video surface before calling `release()`.

## Specifications

| Item | Details |
| --- | --- |
| Android support | API 24 to 36 (Android 7.0+), ABIs `armeabi-v7a` and `arm64-v8a` |
| Media engine | Media3 ExoPlayer `1.5.1`, OkHttp `4.10.0`, Jellyfin FFmpeg decoder `1.5.0+1` |
| Protocols and playlists | Stalker Portal / Ministra, M3U, M3U8, HLS, MPEG-TS, DASH, RTSP |
| Subtitles | SRT, WebVTT, ASS/SSA, TTML, and bitmap track detection |
| Local storage | SQLite with FTS4 and Paging 3, streaming M3U import |
| Builds | Standard (`com.zen.tv`) and error-only log edition (`com.zen.tv.log`, `-PzenLog=true`) |
| Live TV open timeout | 7.5s |

## Build and CI

GitHub Actions builds both signed release APKs in `.github/workflows/sign.yml` and `.github/workflows/buildlog.yml`.

```mermaid
graph LR
    R1[Rust core with cargo-ndk] --> R2[Native ARM libraries]
    R2 --> C1[Actions cache]
    C1 --> G1[Gradle release build]
    G1 --> A1[Signed ZenTV APK]
    G1 --> A2[Signed ZenTV LOG APK]
```

Build the debug APK:

```bash
./gradlew :app:assembleDebug
```

Build the signed release APK (requires `KEYSTORE_PATH`, `STORE_PASSWORD`, and `KEY_PASSWORD`):

```bash
./gradlew :app:assembleRelease
```

Build the error-only log edition (`com.zen.tv.log`):

```bash
./gradlew :app:assembleRelease -PzenLog=true
```

Run unit and Robolectric tests:

```bash
./gradlew :app:testDebugUnitTest
```

### Optional Rust engine build

`rust-core` builds `libstalkerhek_engine.so` for `armeabi-v7a` and `arm64-v8a` (API 24+):

```bash
cd rust-core
cargo ndk -t arm64-v8a --platform 24 -o ../app/src/main/jniLibs -- build --lib --release --features android
cargo ndk -t armeabi-v7a --platform 24 -o ../app/src/main/jniLibs -- build --lib --release --features android
```

Without `libstalkerhek_engine.so`, the app uses the Kotlin localhost HLS server automatically.

## Repository layout

```text
.
├── app/
│   ├── build.gradle.kts              # AGP 9.1.1, Media3 1.5.1, FFmpeg decoder, zenLog flag
│   └── src/
│       ├── main/java/com/example/
│       │   ├── data/                 # SQLite/FTS4, M3U parser, search, Stalker client, matches
│       │   ├── diagnostics/          # Error-only log recorder
│       │   ├── player/               # Live TV player, movies/shows player, HLS proxy, token refresh
│       │   └── ui/                   # Adapters, dialogs, TV/mobile helpers
│       ├── main/java/com/stalkerhek/ # JNI bridge to libstalkerhek_engine.so
│       └── test/                     # JUnit and Robolectric tests
├── rust-core/
│   ├── Cargo.toml                    # stalkerhek-engine 2.0.0 (tokio, axum, reqwest, rustls)
│   └── src/                          # dns, hls, live_hls, mag, proxy, stalker, jni_bridge
└── .github/workflows/                # Signed release and log-edition CI workflows
```

## Configuration notes

- Stalker Portal setup takes a base portal URL (for example `http://portal.example.com/c/`), a MAC address (`00:1A:79:XX:XX:XX`), and an optional STB model.
- Optional third-party keys use `.env` and `.env.example` through the Secrets Gradle Plugin. Do not commit live portal credentials or MAC addresses.

## Topics

`android-tv` `iptv` `stb` `stalker-portal` `stalker-middleware` `ministra` `mag250` `mag254` `mag322` `mag420` `mag424` `stalkerhek` `hls-proxy` `mpeg-ts` `m3u` `m3u8` `live-tv` `channels` `movies` `vod` `shows` `series` `token-handling` `token-refresh` `keep-alive` `watchdog` `doh-dns` `rust` `jni` `media3` `exoplayer` `ffmpeg`
