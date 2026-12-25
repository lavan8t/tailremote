<div align="center">

<img src="assets/icon.png" alt="TailRemote icon" width="128" height="128" />

# TailRemote

**Android ↔ Android & Android ↔ Linux remote control built with pure Material 3 Expressive & zero-JVM Kotlin Multiplatform.**

Powered by [tailrtc](https://github.com/LewisOrton/tailremote) (pure C11 WebRTC + Mbed TLS 3.6.4 + SRTP/DTLS) — no `libwebrtc`, no account required, single 12-digit monospace session code.

</div>

---

## Highlights

- **Single 12-digit session code** — zero URLs, zero tokens, zero sign-up. E2E-encrypted (`0x01` gzip + AES-256-GCM) signaling over `ntfy.sh` with automatic retry/backoff.
- **Direct peer-to-peer first** — advertises Tailscale, Wi-Fi/hotspot/LAN, cellular IPv4, global IPv6, and STUN `srflx` candidates; automatically switches to local network when peers are reachable locally (`LOCAL` / `REMOTE` badge).
- **Android app (`tailremote-android/`)** — pure Material 3 Expressive (`MotionScheme.expressive()`), OLED monochrome + `#C2464B` accent, Strong haptics, two-step onboarding (display name + permissions), hardware `MediaCodec` H.264/H.265 encoder & decoder, lazy capture (encodes only when connected), continuous `AccessibilityService` touch injection, background foreground service (`stopWithTask="false"` + `onTaskRemoved`), system "Stop sharing" detection, high-priority **Allow / Deny** notification, centered auto-spaced code input, and aspect-ratio-fitted viewer.
- **Linux desktop app (`tailremote-kmp/`)** — zero-JVM Kotlin/Native AOT + Skia Compose (`compose-desktop-native.bridge`), adaptive `NavigationRail` on windows `≥ 600.dp` (floating toolbar on narrow windows), keyboard shortcuts, Hyprland/wlroots hosting via `wf-recorder` (`yuv420p`, `bt709`, VBV-capped, single-slice) + `ydotool`/`wtype` input injection with automatic stuck-key/button release on disconnect, and `ffmpeg` BGRA decoding.
- **Optional TURN relay client** — pure C11 RFC 5766 TURN UDP client ([tailrtc_turn.c](tailremote-android/app/src/main/cpp/tailrtc_turn.c)) ready for symmetric CGNAT relay credentials.

## Repository layout

```text
.
├── assets/
│   └── icon.png                 # 512×512 TailRemote app icon
├── patches/
│   └── tailrtc-local.patch      # Small Linux/multi-IP ICE patch on upstream tailrtc
├── tailremote-android/          # Native Android app (Kotlin + Compose M3 Expressive + C11 NDK)
├── tailremote-kmp/              # Zero-JVM Linux desktop app (Kotlin/Native AOT + Skia + C11)
└── RESEARCH.md                  # Initial TailRemote protocol & architecture notes
```

## Architecture

```mermaid
flowchart LR
    A["Android Host / Viewer<br/>(MediaCodec + Accessibility)"] <-->|"E2E Signaling<br/>(AES-256-GCM + ntfy.sh)"| R["ntfy.sh Relay"]
    L["Linux KMP Host / Viewer<br/>(wf-recorder / ffmpeg + ydotool)"] <-->|"E2E Signaling<br/>(AES-256-GCM + ntfy.sh)"| R
    A <-->|"Direct P2P / Local / IPv6<br/>(tailrtc C11: ICE + DTLS + SRTP + SCTP)"| L
```

## Prerequisites & external dependencies

Two upstream dependencies are intentionally excluded from git to keep the repo small:

1. **Upstream `tailrtc` source** (`tailremote-src/`):
   ```bash
   git clone https://github.com/LewisOrton/tailremote.git tailremote-src
   git -C tailremote-src apply ../patches/tailrtc-local.patch
   ```
2. **Mbed TLS 3.6.4** (`tailremote-android/native-deps/mbedtls-3.6.4`):
   ```bash
   mkdir -p tailremote-android/native-deps
   curl -L https://github.com/Mbed-TLS/mbedtls/releases/download/mbedtls-3.6.4/mbedtls-3.6.4.tar.bz2 | tar -xj -C tailremote-android/native-deps
   ```

## Building

### Android (`tailremote-android/`)

Requirements: Android SDK + NDK + CMake, JDK 17+, Gradle.

```bash
cd tailremote-android
gradle :app:testDebugUnitTest :app:assembleRelease
```

Release APKs are emitted to `app/build/outputs/apk/release/` (`arm64-v8a`, `armeabi-v7a`, `x86_64`, ~3.6 MB each with R8).

Install on a connected device:

```bash
adb install -r app/build/outputs/apk/release/app-arm64-v8a-release.apk
```

### Fedora / Linux (`tailremote-kmp/`)

Requirements: `cmake`, `ninja`, `gcc`, `libcurl-devel`, `openssl-devel`, `zlib-devel`, `ffmpeg`. For Hyprland/wlroots screen sharing: `wf-recorder`, `ydotool` (with `ydotoold` running), and `wtype`.

1. Build the C11 bridge (`libtailremote_linux.so`):
   ```bash
   cmake -S tailremote-kmp/native -B tailremote-kmp/native/build -G Ninja
   cmake --build tailremote-kmp/native/build
   ```
2. Build the zero-JVM Kotlin/Native AOT binary:
   ```bash
   cd tailremote-kmp
   gradle linkReleaseExecutableLinuxX64
   ```
3. Run with `build/bin/linuxX64/releaseExecutable/tailremote-kmp.kexe` alongside `data.kres` and `libtailremote_linux.so`.

## Desktop shortcuts (`tailremote-kmp`)

| Shortcut | Action |
|---|---|
| `Ctrl+1` / `Ctrl+2` / `Ctrl+3` | Switch to **Share** / **Control** / **Settings** |
| `Ctrl+Tab` / `Ctrl+Shift+Tab` | Cycle tabs |
| `Ctrl+C` | Copy active share code (on **Share** tab) |
| `Enter` / `Escape` | Allow / Deny incoming connection dialog |
| `Escape` (in Viewer) | Close active session |
| `Ctrl+K` (in Viewer) | Open text input prompt |

## Credits

- Based on the open-source [TailRemote](https://github.com/LewisOrton/tailremote) project and its pure C11 `tailrtc` stack by Lewis Orton.
- TLS/DTLS powered by [Mbed TLS 3.6.4](https://github.com/Mbed-TLS/mbedtls).
