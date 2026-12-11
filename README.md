# gliff-space

An Android client for [`omacom/gliff`](https://github.com/omacom/gliff) designed to run as a resizable 2D spatial window on **PICO Space Pro** and stream one or more remote Hyprland virtual desktops (`gliff-server --headless`).

## Architecture

- **Rust core (`rust/gliff_space_core`, built via `cargo-ndk` → `libgliff_space_core.so`):**
  - Reuses upstream `gliff-proto` and `gliff-transport` (`Framed` 8-byte LE header + CBOR + out-of-band raw payload framing) directly — no protocol reimplementation in Kotlin.
  - **SSH transport (`russh`):** Pure-Rust + `ring` SSH client executing `gliff-server --stdio --headless` with OpenSSH/PEM private key auth (Ed25519, ECDSA, RSA, encrypted keys), optional password fallback, and TOFU SHA-256 host-key pinning.
  - **TCP dev transport (`--connect`):** Direct unauthenticated TCP mode for testing against `gliff-server --listen`.
  - **Phase 1 video:** Advertises `Codec::H264` + `ChromaMode::Single420` so `gliff-server` streams a single low-delay 4:2:0 Annex B H.264 stream with inline SPS/PPS on every IDR keyframe.
  - **Two-way text clipboard:** Implements `gliff-proto`'s `Offer` / `Request` / `Data` / `Ack` / `Abort` flow with echo suppression.
- **Android client (`app/src/main/java/com/gliff/space`):**
  - **Resizable 2D spatial window:** `android:resizeableActivity="true"` + `configChanges` so dragging the PICO Space Pro window triggers debounced `ClientMsg::Resize` without restarting the Activity or dropping SSH.
  - **Hardware H.264 decode:** `H264SurfaceDecoder` configures `MediaCodec` (`video/avc`, low-latency mode on Android 11+) rendering directly to `DesktopSurfaceView`'s `Surface`.
  - **Input:** Maps Android `KeyEvent` → Linux evdev keycodes (`EvdevKeyMap`), absolute touch/ray/hover + `requestPointerCapture()` relative mouse deltas + scroll wheels (`InputMapper`), and releases capture/held keys on **`Shift + Esc`**.
  - **Multi-tab & Multi-window:** Keep multiple live `--headless` tabs open inside one window or tap **New Window** to spawn independent side-by-side PICO spatial windows.

## Prerequisites

- **Rust toolchain** with `aarch64-linux-android` target and `cargo-ndk`:
  ```bash
  rustup target add aarch64-linux-android
  cargo install --locked cargo-ndk
  ```
- **Android SDK & NDK** (API 29+, `ANDROID_HOME` and `ANDROID_NDK_HOME` set, or installed under `~/Android/Sdk`).
- **JDK 17 or 21** (`JAVA_HOME` pointing to JDK 17/21 for Gradle 8.13).

## Build

1. **Cross-compile the Rust native library (`arm64-v8a`):**
   ```bash
   ./scripts/build_rust.sh release
   ```
   This outputs `app/src/main/jniLibs/arm64-v8a/libgliff_space_core.so`.

2. **Build the debug APK:**
   ```bash
   ./gradlew assembleDebug
   ```
   APK output: `app/build/outputs/apk/debug/app-debug.apk`.

## Run Tests

- **Rust unit tests + TCP dev-stream integration test:**
  ```bash
  cd rust && cargo test --workspace
  ```
- **Android / Kotlin unit tests (key map, pointer/scroll mapping, `Shift+Esc` hotkey, Annex B SPS/PPS parser):**
  ```bash
  ./gradlew testDebugUnitTest
  ```

## Install on PICO Space Pro

Connect the headset via USB or wireless ADB, then install:

```bash
adb install -r app/build/outputs/apk/debug/app-debug.apk
adb shell am start -n com.gliff.space/.MainActivity
```

## Testing Against `gliff-server --headless`

### 1. SSH Mode (Production / Recommended)

Ensure `gliff-server` is installed on the remote Hyprland host and your SSH public key is in `~/.ssh/authorized_keys`:

1. Launch **gliff-space** on PICO Space Pro.
2. Tap **+ Host**, keep **SSH (`gliff-server --stdio`)** selected, and enter:
   - **Host / IP:** your Hyprland host (LAN or Tailscale IP)
   - **Port:** `22`
   - **SSH username:** your Linux username
   - **Remote command:** `gliff-server --stdio --headless` (default; add `--low-bandwidth` or `--output DP-1` if desired)
   - **SSH Private Key:** paste or tap **Import Key File** to load your OpenSSH/PEM private key.
3. Tap **Save & Connect**. The first connection pins the host's SHA-256 fingerprint (TOFU).
4. Drag the PICO Space Pro window edges to resize the remote Hyprland virtual monitor dynamically.
5. Tap **Capture** to lock a Bluetooth/USB mouse with `requestPointerCapture()` for relative pointer motion and scroll; press **`Shift + Esc`** to release capture and all held keys.

### 2. Local Dev TCP Mode (`--listen` / `--connect`)

On the Hyprland host, start an unauthenticated development listener (use `adb reverse` over USB so it stays loopback-only):

```bash
# Forward headset port 9000 -> host 127.0.0.1:9000 over USB ADB
adb reverse tcp:9000 tcp:9000

# Start a headless virtual desktop on the Hyprland host
gliff-server --listen 127.0.0.1:9000 --headless --low-bandwidth
```

Then either:
- **In the Android app:** Tap **+ Host** → select **TCP Dev (`--listen`)** → Host `127.0.0.1`, Port `9000` → **Save & Connect**.
- **From the host terminal (CLI harness):**
  ```bash
  cd rust
  cargo run --bin dev_connect -- --connect 127.0.0.1:9000 --frames 30
  ```
  Or test SSH from the host terminal:
  ```bash
  cargo run --bin dev_connect -- --ssh user@host --key ~/.ssh/id_ed25519 --frames 30
  ```
