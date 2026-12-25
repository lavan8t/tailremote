# TailRemote Research & Android-to-Android Architecture

> Date: 2026-12-24  
> Primary sources inspected directly: cloned [`LewisOrton/tailremote`](https://github.com/LewisOrton/tailremote) (`tailremote-src/`), local running `tailremote 2.0.0` host on `fedora`, Google & Maven Central artifact metadata.

## 1. What TailRemote Is & How It Works

TailRemote is a lightweight, open-source (AGPL-3.0) peer-to-peer remote desktop host designed to run over **Tailscale** or **LAN / Direct Network** without third-party relays or vendor accounts ([README.md](tailremote-src/README.md)).

### Native Host Stack (Existing Platforms)
- **macOS, Windows, Linux (Wayland)** hosts only (~0.3–0.57 MB).
- Uses a custom pure-C11 WebRTC *host-only* engine (`TailRTC`, [tailrtc/README.md](tailremote-src/tailrtc/README.md)):
  - Supports **send-only** hardware H.264 / H.265 (HEVC) video, Opus audio, SCTP/DCEP DataChannels, TWCC/GCC BWE, NACK/RTX, PLI/FIR.
  - Explicitly **does not** implement video/audio *receive*, software codecs (VP8/VP9/AV1), NetEq, or AEC3.
- Uses a custom pure-C11 RFC 9112 HTTP/1.1 signaling server (`TailHTTP`).
- Advertises Direct Network hosts over mDNS as `_tailremote._tcp.local` ([tr_mdns.c:21](tailremote-src/linux/src/mdns/tr_mdns.c#L21)).

### HTTP Signaling & Discovery API
Source: [tr_host_http.c](tailremote-src/linux/src/host/tr_host_http.c), [tr_host_offer.c](tailremote-src/linux/src/host/tr_host_offer.c), [tr_host_status.c](tailremote-src/linux/src/host/tr_host_status.c), [tr_host_sessions.c](tailremote-src/linux/src/host/tr_host_sessions.c).

| Method & Path | Purpose | Notes |
| --- | --- | --- |
| `GET /api/device` | Service fingerprint | Returns `{ service: "tailremote", name, deviceType, language, viewing, lan[] }` |
| `GET /api/status` | Host capabilities & displays | Returns `{ name, platform, deviceType, url, screenRecording, accessibility, codecs[], displays[], sessions[], connections }` |
| `POST /api/auth` | Direct Network login | Body `{ token }`; sets `Set-Cookie: tr_auth=<token>; HttpOnly; SameSite=Strict` |
| `GET /T/<token>` | Direct Network token link | Sets `tr_auth` cookie and redirects `302 /` |
| `POST /api/offer` | WebRTC SDP exchange | Body `{ sdp, displayID, fps, audio, showCursor, clientId, maxBitrateMbps?, codec?, preferredCodec?, maxWidth?, maxHeight? }`; returns `{ sessionID, sdp }` |
| `DELETE /api/sessions/<id>` | Close session | Tears down PeerConnection & capture |
| `GET /api/sessions/<id>/stats` | Live encoder/transport stats | Bitrate, frame size, fps, encoder backend |
| `POST /api/sessions/<id>/stream` | Runtime tuning | `{ fps?, updateBitrate?, maxBitrateMbps?, showCursor? }` |
| `GET / POST /api/clipboard` | Clipboard read/write | Plain text sync |

Security rules enforced by TailRemote hosts:
- `POST`/`DELETE`/`PUT`/`PATCH` require matching `Origin` header (`http://<host>` for direct mode, `https://<ts-host>` for Tailscale Serve).
- Tailscale Serve mode checks `Tailscale-Funnel-Request` absence and `100.64.0.0/10` / `fd7a:115c:a1e0::/48` caller IPs.
- Direct mode enforces `tr_auth` cookie or `/T/<token>` with per-IP rate limiting (5 fails / 60 s → `429`).

### WebRTC DataChannel Wire Protocol
Source: [input-sender.js](tailremote-src/web/input-sender.js), [session.js](tailremote-src/web/session.js), [tr_host_media.c](tailremote-src/linux/src/host/tr_host_media.c), [input-soft-keyboard.js](tailremote-src/web/input-soft-keyboard.js).

Two DataChannels created by the client (viewer) on `RTCPeerConnection({ iceServers: [] })`:
1. `input` — reliable, ordered, binary.
2. `mouse` — unordered, `maxRetransmits: 0`, binary (for hover moves when no buttons are pressed).

**Client → Host binary opcodes (all little-endian, normalized coordinates `0..65535`):**

| Op | Size | Format |
| --- | --- | --- |
| `0x01` | 10 B | Mouse move: `[op:u8][mods:u8][x:u16][y:u16][seq:u32]` |
| `0x02` | 11 B | Mouse down: `[op:u8][mods:u8][button:u8][x:u16][y:u16][seq:u32]` |
| `0x03` | 11 B | Mouse up: `[op:u8][mods:u8][button:u8][x:u16][y:u16][seq:u32]` |
| `0x04` | 15 B | Wheel: `[op:u8][mods:u8][flags:u8][x:u16][y:u16][dx:f32][dy:f32]` (`flags`: bit0=pixel, bit1=hasCoords) |
| `0x05` | 4+N B | Key down: `[op:u8][mods:u8][repeat:u8][len:u8][domCode:utf8]` |
| `0x06` | 4+N B | Key up: `[op:u8][mods:u8][repeat:u8][len:u8][domCode:utf8]` |
| `0x07` | 3+N B | Text: `[op:u8][len:u16][utf8]` |
| `0x08` | 11 B | Magnify: `[op:u8][phase:u8][hasPos:u8][x:u16][y:u16][amount:f32]` |

Modifier bitmask: `Shift=1`, `Ctrl=2`, `Alt=4`, `Meta=8`.  
UTF-8 text control messages on `input`: `"request-keyframe"`, `"video-ready"`, `"direction-switched"`, `"session-replaced"`, `"display-configuration-changed"`.  
Android-to-Android extension (ignored harmlessly by desktop hosts): `"android-action:<back|home|recents|notifications|quick_settings|lock|power>"`.

**Host → Client binary opcodes:**
- `0x10`: cursor embedded `[op:u8][embedded:u8]`
- `0x11`: cursor shape `[op:u8][len:u8][name:utf8]`
- `0x12`: clipboard text `[op:u8][flags:u8][len:u32][utf8]`
- `0x13`: clipboard file list
- `0x14`: SAS result
- `0x15`: clipboard rich
- `0x16`: host update state

## 2. Making TailRemote Work for Android-to-Android

### Why not compile `TailRTC` for Android?
- `TailRTC` is **send-only** (no WebRTC receive, no decoder/renderer). An Android-to-Android app needs **both** host (capture + encode + send) and viewer (receive + decode + render).
- Using `io.getstream:stream-webrtc-android:1.3.10` provides both WebRTC host AND viewer roles, pre-built for `arm64-v8a`, `armeabi-v7a`, and `x86_64`, with hardware `MediaCodec` H.264/HEVC encoding & decoding and built-in `ScreenCapturerAndroid` (`MediaProjection`) and `SurfaceViewRenderer`.

### Android Host Capabilities & Platform Realities
- **Screen capture**: `MediaProjection` + foreground service (`foregroundServiceType="mediaProjection"` on Android 10+). Note: Android requires user consent per projection session via the system prompt (cannot be bypassed without root/system privileges).
- **Touch/gesture/control injection (no root)**: `AccessibilityService` supports:
  - `dispatchGesture(...)` for taps, long-presses, drags, and scroll swipes.
  - `performGlobalAction(...)` for Back, Home, Recents, Notifications, Quick Settings, Power Dialog, and Lock Screen (API 28+).
  - `ACTION_SET_TEXT` / `ACTION_PASTE` on focused editable nodes for remote text input.
  - Limitation: `FLAG_SECURE` windows (banking apps, DRM video) appear black under `MediaProjection` and some system UI dialogs restrict accessibility gestures by OS security policy.
- **Networking**: Works directly over **Tailscale VPN** (`100.64.0.0/10` / `fd7a:115c:a1e0::/48`) and **LAN / Wi-Fi Direct** using TailRemote's Direct Network protocol (HTTP + `tr_auth` token auth + mDNS `_tailremote._tcp.`).
- **Interoperability**:
  - Android → Android (same app in Host + Viewer roles)
  - Android → Linux / macOS / Windows (connects to existing TailRemote desktop hosts like the live `https://fed.tailed95e6.ts.net:7443` host!)
  - Browser / Desktop → Android (implements identical `/api/*` + WebRTC + binary DataChannel contract)

## 3. Jetpack Compose Material 3 Expressive Feasibility (Dec 2026)

Verified directly from Google Maven (`dl.google.com/dl/android/maven2`) and Maven Central:
- `androidx.compose.material3:material3`: **`1.5.0`** (stable — M3 Expressive APIs graduated to stable) and **`1.6.0-alpha03`** (latest alpha, Dec 16, 2026).
- `androidx.compose:compose-bom`: **`2026.12.00`**
- `com.android.tools.build:gradle`: **`9.5.3`**
- `org.jetbrains.kotlin:kotlin-gradle-plugin`: **`2.5.0`**
- `io.getstream:stream-webrtc-android`: **`1.3.10`**
- `com.squareup.okhttp3:okhttp`: **`5.5.1`**
- `androidx.datastore:datastore-preferences`: **`1.3.0`**

### Pure Pre-Built M3 Expressive Components Used (Zero Custom Components)
Every visual control in the app is a stock Material 3 Expressive composable from `androidx.compose.material3`:
- `MaterialExpressiveTheme` + dynamic color (`dynamicDarkColorScheme` / `dynamicLightColorScheme`)
- `Scaffold`, `CenterAlignedTopAppBar`, `NavigationBar` / `NavigationRail` (via `WindowSizeClass`)
- `SegmentedListItem` / `ListItem`, `ElevatedCard`, `OutlinedCard`, `Card`
- `HorizontalFloatingToolbar` (floating viewer controls)
- `SplitButtonLayout`, `ButtonGroup`, `ToggleButton` (modifiers & quality/mode controls)
- `Button`, `FilledTonalButton`, `OutlinedButton`, `TextButton`, `IconButton`, `FilledTonalIconButton`, `ExtendedFloatingActionButton`
- `Switch`, `FilterChip`, `AssistChip`, `Slider`, `OutlinedTextField`
- `CircularWavyProgressIndicator`, `LinearWavyProgressIndicator`
- `ModalBottomSheet`, `AlertDialog`, `SnackbarHost`, `HorizontalDivider`, `Badge`
- Only non-M3 view: WebRTC's `SurfaceViewRenderer` wrapped in `AndroidView` to render the hardware-decoded video stream.

### Live Note on Local Host
On this machine (`fedora`), `tailremote-host.service` (TailRemote `2.0.0`) is running and reachable at `https://fed.tailed95e6.ts.net:7443` with codecs `["H265", "H264"]`, display `eDP-1` (`1920x1080@144Hz`).
