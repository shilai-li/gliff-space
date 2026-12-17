# AGENTS.md — gliff-space

## Project Overview

**gliff-space** is a spatial remote-desktop client for the official `omacom/gliff` (`gliff-server`), built **exclusively for PICO Space Pro (PICO OS 6.3+)**. It combines a pure-Rust `russh` + `gliff-proto` JNI core (`rust/gliff_space_core`) with a Kotlin Android + PICO Spatial SDK `6.3.4` app (`app/`).

- **Supported Target:** **PICO Space Pro (PICO OS 6.3+)** only. Do **not** add fallback hacks for standard Android phones/tablets, older PICO OS versions, or other XR platforms.
- **Linux Host Compatibility:** Keep the remote Omarchy / Hyprland host on the default official `gliff-server` package; all client optimizations belong in this repository (`app/` and `rust/gliff_space_core`).

---

## UI & Interaction Rules (PICO OS 6.3 Cloud Crystal Day Theme)

Match native PICO OS 6.3 system Settings across all screens, dialogs, and floating controls:

- **Cloud Crystal Day Theme (not dark/black):**
  - Wrap SpatialUI Compose content in `PicoTheme` (`com.pico.spatial.ui.design.PicoTheme`) and use light/daylight Material3 themes (`Theme.Material3.Light.NoActionBar` in `app/src/main/res/values/themes.xml`) for Android views, host lists, and dialogs.
  - Ink & accents: crisp dark ink `#1C1E21` / `#111827` primary, `#B31C1E21` / `#475569` secondary, and PICO semantic interaction blue `#2563EB` / `#3377FF` for active states.
  - Keep floating `Augment` containers (`enableMaterialBackground = true`, `cornerRadius = 32.dp`) transparent — **never** paint an opaque dark or heavy white fill over `enableMaterialBackground = true`, so PICO OS 6.3's native translucent frosted-glass Cloud Crystal material refracts cleanly.
  - Anchor the floating bottom control bar strictly outside the window bottom edge via `Augment` (`anchor = NormalizedPoint3D.BottomFront`, `alignment = AugmentContentAlignment.TopCenter`, `offset = DpOffset3D(0.dp, 24.dp, 16.dp)`, `cornerRadius = 32.dp`, `enableMaterialBackground = true`, `focusable = false`) so it never covers remote desktop pixels or steals keyboard/Super-key focus.
- **Eye-Focus-Only Button Capsule Interaction:**
  - At rest (not eye-focused), buttons, tabs, and chips show **only crisp text/icons directly on the translucent Cloud Crystal glass** — no permanent button box, border, or solid fill. Indicate active toggles (`Super ✓`, `Audio ✓`, `Release`) with PICO blue text (`#2563EB`) rather than permanent filled pill boxes.
  - **Only** the currently eye-focused / hovered button reveals a frosted-white Cloud Crystal capsule (`Color(0xEBFFFFFF)`, `RoundedCornerShape(18.dp)`).
  - On PICO OS 6.3, eye-gaze hover runs inside the compositor and does **not** dispatch Compose `HoverInteraction` to the client process. Always use `Modifier.spatialHoverEffect` + `SpatialHoverEffectGroup` (`com.pico.spatial.ui.foundation.hover.*`): give each button its own `SpatialHoverEffectGroup.obtain()`, attach `Behavior.Trigger` on the outer clickable `Box`, and place a `matchParentSize()` background `Box` behind the label with `Behavior.TriggerAndResponder` + `spatialHoverEffect { ctx -> animation(tween(durationMillis = 120)) { alpha(if (ctx.isActive) 1f else 0f) } }` + `.background(Color(0xEBFFFFFF))`. See `app/src/main/java/com/gliff/space/ui/SpatialControlAugment.kt`.

---

## Core Architecture & Constraints

- **SDK Baseline (PICO Space Pro only):**
  - `com.pico.spatial:bom:6.3.4`, `compileSdk = 35`, `minSdk = 35`, `targetSdk = 35`, ABI `arm64-v8a`, Gradle JDK 21 (`JAVA_HOME=/home/shilai_li/.local/share/mise/installs/java/21.0.2`).
  - `app/build.gradle.kts` intentionally excludes upstream `androidx.compose.ui` (`ui`, `ui-graphics`, `ui-text`) and `androidx.compose.foundation` (`foundation`) so PICO SpatialUI's bundled Compose artifacts do not collide. Do not re-add conflicting upstream Compose dependencies.
- **Display & Spatial Window Layout:**
  - Keep the host laptop's internal screen on/untouched.
  - Mirror mode (`--output auto`) matches the host laptop screen and uses a trap-guarded `SoftwareCursorGuard` (`hl.config({ cursor = { no_hardware_cursors = 1 } })` with fallback to `hyprctl keyword`) so Hyprland composites the authentic native cursor directly into the stream and restores the original setting on disconnect.
  - Headless mode (`--headless`) defaults to `3840×1600 @ 2.0×`.
  - Planar `SpatialWindowSizing` respects PICO OS 6.3 bounds (`320×180 dp` to `2700×1800 dp`); keep default 60 Hz refresh pacing to match stock `gliff-server`.
  - Left/Right wing windows use dedicated `gliff_wing_left` and `gliff_wing_right` containers (`Placement.left` / `Placement.right` with `56.dp` spacing) and non-destructive `SpatialWindowSlotPlanner.peekRequestedSize(...)` (PICO invokes `WindowContainer` `properties` lambdas multiple times per `openWindowContainer()`). Hyprland wing alignment uses `hyprctl eval "hl.monitor(...)"` (Hyprland 0.57+ Lua config) with legacy `hyprctl keyword monitor` fallback.
- **Media, SSH & JNI:**
  - Video frames and PCM audio cross JNI via zero-copy direct `ByteBuffer`s; audio runs on a dedicated `gliff-jni-audio` thread with buffer pooling in `PcmAudioPlayer`, deduplicated across windows per host via `HostAudioCoordinator`.
  - Prefer hardware-accelerated AES-GCM SSH ciphers (`aes128-gcm` / `aes256-gcm`) and Qualcomm `.low_latency` hardware decoders (`c2.qti.avc.decoder.low_latency`, plus `c2.qti.av1.decoder.low_latency` / `c2.qti.hevc.decoder.low_latency` readiness) on `URGENT_DISPLAY` priority threads.
  - Always send `FrameAck` synchronously after `onVideoFrame` returns over the writer task's biased fast lane (even if `H264SurfaceDecoder` dropped/skipped the frame while awaiting a keyframe) so `gliff-server`'s in-flight frame credit window never deadlocks; coalesce stale `MediaCodec` output buffers on throttled surfaces and reset `MediaCodec` after repeated input timeouts.
- **Security:**
  - Never commit SSH private keys, host IPs, usernames, or credentials. Saved host profiles in `HostProfileStore` are encrypted at rest with Android Keystore AES-256-GCM (`GLIFFENC1:`).

---

## Key Files

- **Spatial App & UI:** `GliffApplication.kt` (wing containers), `MainActivity.kt`, `ui/SpatialLaunchScreen.kt` (distance-optimized Cloud Crystal launch/host picker), `ui/SpatialControlAugment.kt` (Cloud Crystal bottom bar), `ui/SpatialPanelSheets.kt` (floating Resolution/Host sheets), `design/{launch,index,panels}.html` (Cloud Crystal design specs).
- **Video, Audio & Input:** `video/H264SurfaceDecoder.kt`, `video/DesktopSurfaceView.kt`, `video/SpatialWindowSizing.kt`, `audio/PcmAudioPlayer.kt`, `audio/HostAudioCoordinator.kt`, `input/{InputMapper,EvdevKeyMap,GliffKeyCaptureService,ClipboardBridge}.kt`.
- **Session & Persistence:** `core/{NativeBridge,SessionTab,HostProfileStore,ReconnectPolicy,WindowLaunchPlanner,SpatialWindowSlotPlanner}.kt`.
- **Rust Core (`rust/gliff_space_core/src/`):** `lib.rs`, `protocol.rs`, `transport.rs`, `jni_bridge.rs`, `clipboard.rs`.

---

## Verification Before Finishing Changes

1. Rust unit tests: `cd rust && cargo test --workspace`
2. Rebuild Android native library (whenever Rust changes): `./scripts/build_rust.sh release`
3. Android unit tests & debug APK: `JAVA_HOME=/home/shilai_li/.local/share/mise/installs/java/21.0.2 ./gradlew testDebugUnitTest assembleDebug`
4. On-device check (when PICO Space Pro is connected): `pico-cli app install app/build/outputs/apk/debug/app-debug.apk --replace --device <serial>`
