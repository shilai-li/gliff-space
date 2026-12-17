# gliff-space

An Android Spatial remote-desktop client for the official [`omacom/gliff`](https://github.com/omacom/gliff) server (`gliff-server`), built **exclusively for PICO Space Pro (PICO OS 6.3)**. Stream Hyprland desktops as native 1:1 planar spatial windows with low-latency hardware video, desktop audio, auto-aligned multi-monitor wings, and full hardware keyboard/mouse support.

> **Device Compatibility:** **PICO Space Pro (PICO OS 6.3+)** only. This app relies directly on PICO OS 6.3 Spatial SDK (`6.3.4`, API 35, `arm64-v8a`) APIs (`WindowContainer`, `Augment`, `SpatialContainerUtils`, `Modifier.spatialHoverEffect`) and Qualcomm Snapdragon XR2+ `.low_latency` decoders. Standard Android phones/tablets, older PICO headsets, and other XR platforms are **not** supported.

## Features

- **PICO Space Pro Native Spatial Windows & Cloud Crystal Day UI:**
  - Dynamically resizes planar `WindowContainer`s via `SpatialContainerUtils` (`SpatialWindowSizing`, up to `2700×1800 dp`) to match the remote display's exact aspect ratio and logical scale with zero black bars.
  - Floating bottom `Augment` control bar anchored strictly below the window edge on PICO OS 6.3's native translucent Cloud Crystal glass, with compositor-level eye-focus-only capsules (`Modifier.spatialHoverEffect` + `SpatialHoverEffectGroup`) that never cover remote desktop pixels or steal keyboard focus.
- **Left / Right Auto-Aligned Wing Windows + Hyprland Layout Sync:**
  - Open Left (`← Left`) or Right (`Right →`) wing windows anchored flush beside the main spatial window (`gliff_wing_left` / `gliff_wing_right`).
  - Automatically positions the new `--headless` Hyprland output (`gliff-1`, `gliff-2`) flush to the matching left or right edge of your anchor monitor (`eDP-1`) via `hyprctl eval "hl.monitor(...)"` over SSH so cursor movement across screens matches your spatial layout 1:1.
- **Mirror & 4K Ultrawide Headless Modes:**
  - **Mirror (`--output auto`):** Mirrors your host's active Hyprland monitor (e.g. `3072×1920 @ 2×`) while keeping the laptop screen on. Temporarily enables Hyprland software-composited cursors (`cursor:no_hardware_cursors = 1`) over a trap-guarded SSH channel so the authentic native cursor theme renders directly in the stream and restores cleanly on disconnect.
  - **Headless (`--headless`):** Creates a private virtual Hyprland output defaulting to **4K Ultrawide (`3840×1600 @ 2×` → `1920×800 dp`)**, leaving the host's internal screen untouched.
  - **On-the-fly resolution presets (`Res`):** Switch any headless window between `4K Ultrawide (3840×1600 @ 2× / 1.5×)`, `UWQHD (3440×1440 @ 1.5×)`, `Computer Native (3072×1920 @ 2×)`, `HiDPI 16:10 (2560×1600 @ 1.5×)`, `Full HD (1920×1080 @ 1×)`, or `Fit Spatial Window`.
- **Ultra-Low-Latency Qualcomm Hardware Decode & Fast SSH Pipeline:**
  - `H264SurfaceDecoder` explicitly selects Qualcomm's dedicated `.low_latency` `MediaCodec` pipeline (`c2.qti.avc.decoder.low_latency`, plus `c2.qti.av1.decoder.low_latency` / `c2.qti.hevc.decoder.low_latency` readiness) on `URGENT_DISPLAY` priority threads, coalescing stale output frames on throttled surfaces (`setFpsDivisor`) and self-recovering cleanly.
  - Zero-copy direct `ByteBuffer` JNI video/audio delivery, hardware-accelerated AES-GCM SSH cipher preference (`aes128-gcm` / `aes256-gcm`), and a dedicated high-priority `FrameAck` fast lane to keep stock `gliff-server`'s congestion controller smooth at up to 60 fps.
- **Desktop Audio Streaming (`PICO-Headset`):** Opens a parallel SSH channel on the existing `russh` session that creates a temporary PipeWire/PulseAudio virtual sink (`PICO-Headset`), routes desktop audio to it (silencing laptop speakers), and streams 48 kHz 16-bit stereo PCM on a dedicated `gliff-jni-audio` thread into Android's low-latency `AudioTrack`. Automatically deduplicates audio across multiple spatial windows to the same host and restores the host's previous default sink on mute or disconnect.
- **Full Keyboard, Mouse & Super-Key Capture:**
  - Maps Android `KeyEvent` → Linux evdev keycodes (`EvdevKeyMap`), absolute touch/ray/hover, relative captured mouse deltas (`requestPointerCapture()`), and scroll wheels (`InputMapper`).
  - Optional Android `AccessibilityService` (`GliffKeyCaptureService`) forwards hardware `Super` / `Alt+Tab` shortcuts (`Super+Space`, `Super+Enter`, etc.) straight to Hyprland while `gliff-space` is focused; press **`Shift + Esc`** to release pointer capture and held keys.
- **Two-Way Clipboard & Encrypted Host Profiles:**
  - Implements `gliff-proto`'s `Offer` / `Request` / `Data` / `Ack` / `Abort` text clipboard flow with echo suppression.
  - Saved SSH profiles (including private keys and passwords) are encrypted at rest in `HostProfileStore` using Android Keystore AES-256-GCM (`GLIFFENC1:`), with exponential-backoff auto-reconnect (`ReconnectPolicy`).

## Architecture

- **Rust core (`rust/gliff_space_core` → `libgliff_space_core.so`):**
  - Reuses upstream `gliff-proto` and `gliff-transport` (`Framed` 8-byte LE header + CBOR + out-of-band raw payload framing) directly against the stock official `gliff-server`.
  - Pure-Rust + `ring` SSH client (`russh`) with hardware AES-GCM preference, OpenSSH/PEM key auth (Ed25519, ECDSA, RSA, encrypted keys), password fallback, TOFU SHA-256 host-key pinning, automatic `HYPRLAND_INSTANCE_SIGNATURE` monitor probing & alignment, Mirror software-cursor guard, and on-demand SSH PipeWire audio capture (`PcmFrameAligner`).
  - Direct unauthenticated TCP dev transport (`--connect`) for testing against `gliff-server --listen`.
- **Android Spatial client (`app/src/main/java/com/gliff/space`):**
  - Built exclusively for **PICO Space Pro** on PICO Spatial SDK `6.3.4` (`com.pico.spatial:bom:6.3.4`, `minSdk = 35`, `compileSdk = 35`, `targetSdk = 35`, `arm64-v8a`).
  - Multi-tab & multi-window (`gliff_desktop`, `gliff_wing_left`, `gliff_wing_right` with `56 dp` spatial gap) with per-host audio coordination (`HostAudioCoordinator`).
- **UI Design Specs (`design/`):**
  - Standalone interactive HTML specs documenting the distance-optimized Cloud Crystal launch screen (`design/launch.html`), Stage 1 Left/Right auto-aligned wing layout (`design/index.html`), and floating Resolution / Host panels (`design/panels.html`).

## Prerequisites

- **Target Headset:**
  - **PICO Space Pro** running **PICO OS 6.3+** (only supported device).
- **Remote Linux Host (Omarchy / Hyprland):**
  - Official [`omacom/gliff`](https://github.com/omacom/gliff) (`gliff-server`) installed and SSH key access configured in `~/.ssh/authorized_keys`.
  - PipeWire / PulseAudio (`pactl` + `parec`, or `pw-cat` fallback) for desktop audio streaming.
- **Build Machine:**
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
- **Android / Kotlin unit tests (key map, pointer/scroll mapping, Super-key capture, Annex B SPS/PPS parser, window launch/slot planners, profile encryption & reconnect policy, audio coordinator):**
  ```bash
  ./gradlew testDebugUnitTest
  ```

## Install on PICO Space Pro

Connect your PICO Space Pro via USB or wireless ADB, then install and launch:

```bash
adb install -r app/build/outputs/apk/debug/app-debug.apk
adb shell am start -n com.gliff.space/.MainActivity
```

## Usage

### SSH Mode (Recommended)

1. Launch **gliff-space** on **PICO Space Pro** and tap **+ Host**.
2. Keep **SSH (`gliff-server --stdio`)** selected, choose **Mirror (`--output auto`)** or **Headless (`--headless`)**, and enter:
   - **Host / IP:** your Hyprland host (LAN or Tailscale IP)
   - **Port:** `22`
   - **SSH username:** your Linux username
   - **SSH Private Key:** paste or tap **Import Key File** to load your OpenSSH/PEM private key.
3. Tap **Save & Connect** (the first connection pins the host's SHA-256 fingerprint via TOFU).
4. Controls in the floating bottom Cloud Crystal `Augment` bar (hover with eye gaze to reveal capsules):
   - **Res (`3072×1920` / `Fit`):** switch remote headless display resolution (`3840×1600 @ 2×`, `3440×1440 @ 1.5×`, etc.).
   - **Super Keys… / Super ✓:** enable the Accessibility Service once to forward `Super+Space`, `Super+Enter`, and `Alt+Tab` to Hyprland.
   - **Audio ✓ / Muted:** toggle or transfer the `PICO-Headset` PipeWire audio stream to the current window.
   - **Capture / Release:** lock a Bluetooth/USB mouse with `requestPointerCapture()`; press **`Shift + Esc`** to release capture and held keys.
   - **Config:** edit the active host's SSH connection profile and display mode.
   - **+ Host:** add a new SSH or TCP dev host profile.
   - **New Window → `← Left` / `Right →`:** open (or focus) an auto-aligned left or right spatial wing window synced to Hyprland's monitor layout.
   - **`▾` / `▲`:** collapse the bar into a compact status pill (host name + live resolution/FPS/bitrate/codec) or expand it back.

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
