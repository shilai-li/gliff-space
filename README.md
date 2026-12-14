# gliff-space

An Android Spatial client for [`omacom/gliff`](https://github.com/omacom/gliff) designed for **PICO OS 6.3 (PICO Space Pro)** to stream remote Hyprland desktops (`gliff-server`) as native 1:1 planar spatial windows with low-latency hardware video, desktop audio, and full hardware keyboard/mouse support.

## Features

- **PICO OS 6.3 Spatial Planar Windows:** Dynamically resizes the `WindowContainer` via `SpatialContainerUtils` (`SpatialWindowSizing`) to match the remote display's exact aspect ratio and logical scale with zero black bars, auto-hiding the top bar while streaming.
- **Mirror & 4K Ultrawide Headless Modes:**
  - **Mirror (`--output auto`):** Mirrors your host's active Hyprland monitor (e.g. `3072×1920 @ 2×`) with a Canvas-rendered remote cursor overlay. Tapping **New Window** from a mirror session spawns an independent `--headless` window matching your internal monitor's resolution.
  - **Headless (`--headless`):** Creates a private virtual Hyprland output defaulting to **4K Ultrawide (`3840×1600 @ 2×` → `1920×800 dp`)**, leaving the host's internal screen untouched. Tapping **New Window** from a headless session opens another `3840×1600 @ 2×` ultrawide window.
  - **On-the-fly resolution presets (`Res`):** Switch any headless window between `4K Ultrawide (3840×1600 @ 2× / 1.5×)`, `UWQHD (3440×1440 @ 1.5×)`, `Computer Native (3072×1920 @ 2×)`, `HiDPI 16:10 (2560×1600 @ 1.5×)`, `Full HD (1920×1080 @ 1×)`, or `Fit Spatial Window`.
- **Low-Latency Hardware H.264 Decode:** `H264SurfaceDecoder` configures Qualcomm low-latency `MediaCodec` (`video/avc`, `KEY_LOW_LATENCY`, QTI decode-order vendor keys) rendering directly to `DesktopSurfaceView`'s `Surface` on a dedicated drain thread.
- **Desktop Audio Streaming (`PICO-Headset`):** Opens a parallel SSH channel on the existing `russh` session that creates a temporary PipeWire/PulseAudio virtual sink (`PICO-Headset`), routes desktop audio to it (silencing laptop speakers), and streams 48 kHz 16-bit stereo PCM into Android's low-latency `AudioTrack`. Automatically deduplicates audio across multiple spatial windows to the same host and restores the host's previous default sink on mute or disconnect.
- **Full Keyboard, Mouse & Super-Key Capture:**
  - Maps Android `KeyEvent` → Linux evdev keycodes (`EvdevKeyMap`), absolute touch/ray/hover, relative captured mouse deltas (`requestPointerCapture()`), and scroll wheels (`InputMapper`).
  - Optional Android `AccessibilityService` (`GliffKeyCaptureService`) forwards hardware `Super` / `Alt+Tab` shortcuts (`Super+Space`, `Super+Enter`, etc.) straight to Hyprland while `gliff-space` is focused; press **`Shift + Esc`** to release pointer capture and held keys.
- **Two-Way Clipboard:** Implements `gliff-proto`'s `Offer` / `Request` / `Data` / `Ack` / `Abort` text clipboard flow with echo suppression.

## Architecture

- **Rust core (`rust/gliff_space_core` → `libgliff_space_core.so`):**
  - Reuses upstream `gliff-proto` and `gliff-transport` (`Framed` 8-byte LE header + CBOR + out-of-band raw payload framing) directly.
  - Pure-Rust + `ring` SSH client (`russh`) with OpenSSH/PEM key auth (Ed25519, ECDSA, RSA, encrypted keys), password fallback, TOFU SHA-256 host-key pinning, automatic `HYPRLAND_INSTANCE_SIGNATURE` monitor probing, and on-demand SSH PipeWire audio capture (`PcmFrameAligner`).
  - Direct unauthenticated TCP dev transport (`--connect`) for testing against `gliff-server --listen`.
- **Android client (`app/src/main/java/com/gliff/space`):**
  - Built on PICO Spatial SDK `6.3.4` (`com.pico.spatial:bom:6.3.4`, `minSdk = 35`).
  - Multi-tab & multi-window (`FLAG_ACTIVITY_NEW_DOCUMENT | FLAG_ACTIVITY_MULTIPLE_TASK`) with per-host audio coordination (`HostAudioCoordinator`).

## Prerequisites

- **Remote Linux host:**
  - Hyprland with [`gliff-server`](https://github.com/omacom/gliff) installed and SSH key access configured in `~/.ssh/authorized_keys`.
  - PipeWire / PulseAudio (`pactl` + `parec`, or `pw-cat` fallback) for desktop audio streaming.
- **Build machine:**
  - **Rust toolchain** with `aarch64-linux-android` target and `cargo-ndk`:
    ```bash
    rustup target add aarch64-linux-android
    cargo install --locked cargo-ndk
    ```
  - **Android SDK & NDK** (API 35+, `ANDROID_HOME` and `ANDROID_NDK_HOME` set, or installed under `~/Android/Sdk`).
  - **JDK 17 or 21** (`JAVA_HOME` pointing to JDK 17/21 for Gradle 8.13).

## Build

1. **Cross-compile the Rust native library (`arm64-v8a`):**
   ```bash
   ./scripts/build_rust.sh release
   ```
   Outputs `app/src/main/jniLibs/arm64-v8a/libgliff_space_core.so`.

2. **Build the debug APK:**
   ```bash
   ./gradlew assembleDebug
   ```
   Outputs `app/build/outputs/apk/debug/app-debug.apk`.

## Run Tests

- **Rust unit tests + TCP dev-stream integration test:**
  ```bash
  cd rust && cargo test --workspace
  ```
- **Android / Kotlin unit tests (key map, pointer/scroll mapping, Super-key capture, Annex B SPS/PPS parser, window launch planner, audio coordinator):**
  ```bash
  ./gradlew testDebugUnitTest
  ```

## Install on PICO Space Pro

Connect the headset via USB or wireless ADB, then install and launch:

```bash
adb install -r app/build/outputs/apk/debug/app-debug.apk
adb shell am start -n com.gliff.space/.MainActivity
```

## Usage

### SSH Mode (Recommended)

1. Launch **gliff-space** on PICO Space Pro and tap **+ Host**.
2. Keep **SSH (`gliff-server --stdio`)** selected, choose **Mirror (`--output auto`)** or **Headless (`--headless`)**, and enter:
   - **Host / IP:** your Hyprland host (LAN or Tailscale IP)
   - **Port:** `22`
   - **SSH username:** your Linux username
   - **SSH Private Key:** paste or tap **Import Key File** to load your OpenSSH/PEM private key.
3. Tap **Save & Connect** (the first connection pins the host's SHA-256 fingerprint via TOFU).
4. Optional controls in the auto-hiding top bar (`⋯` in the top-right reveals it):
   - **Res:** switch remote headless display resolution (`3840×1600 @ 2×`, `3440×1440 @ 1.5×`, etc.).
   - **Super Keys… / Super ✓:** enable the Accessibility Service once to forward `Super+Space`, `Super+Enter`, and `Alt+Tab` to Hyprland.
   - **Audio ✓ / Muted:** toggle or transfer the `PICO-Headset` PipeWire audio stream to the current window.
   - **Capture:** lock a Bluetooth/USB mouse with `requestPointerCapture()`; press **`Shift + Esc`** to release capture and held keys.
   - **New Window:** open a side-by-side spatial window (laptop-matching `--headless` from Mirror; `3840×1600 @ 2×` ultrawide from Headless).

### Local Dev TCP Mode (`--listen` / `--connect`)

On the Hyprland host, forward port 9000 over USB ADB and start a local listener:

```bash
adb reverse tcp:9000 tcp:9000
gliff-server --listen 127.0.0.1:9000 --headless --low-bandwidth
```

Then either tap **+ Host → TCP Dev (`--listen`)** (`127.0.0.1:9000`) in the app, or test from the host terminal:

```bash
cd rust
cargo run --bin dev_connect -- --connect 127.0.0.1:9000 --frames 30
```

## License

Released under the [MIT License](LICENSE).
