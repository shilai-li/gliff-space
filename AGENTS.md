# AGENTS.md — gliff-space

## Project Overview

**gliff-space** is an Android spatial remote-desktop client for `omacom/gliff` on **PICO OS 6.3 (PICO Space Pro)**, combining a pure-Rust `russh` + `gliff-proto` JNI core (`rust/gliff_space_core`) with a Kotlin Android + PICO Spatial SDK `6.3.4` app (`app/`).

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

- **SDK Baseline:** `com.pico.spatial:bom:6.3.4`, `compileSdk = 35`, `minSdk = 35`, `targetSdk = 35`, ABI `arm64-v8a`, Gradle JDK 21 (`JAVA_HOME=/home/shilai_li/.local/share/mise/installs/java/21.0.2`).
- **Display modes:**
  - Keep the host laptop's internal screen on/untouched.
  - Mirror mode (`--output auto`) matches the host laptop screen; Headless mode (`--headless`) defaults to `3840×1600 @ 2.0×`.
  - Planar `SpatialWindowSizing` respects PICO OS 6.3 bounds (`320×180 dp` to `2700×1800 dp`).
- **Media & JNI:**
  - Video frames and PCM audio cross JNI via zero-copy direct `ByteBuffer`s; audio runs on a dedicated `gliff-jni-audio` thread with buffer pooling in `PcmAudioPlayer`.
  - Always send `FrameAck` synchronously after `onVideoFrame` returns (even if `H264SurfaceDecoder` dropped/skipped the frame while awaiting a keyframe) so `gliff-server`'s in-flight frame credit window never deadlocks; coalesce stale `MediaCodec` output buffers on throttled surfaces and reset `MediaCodec` after repeated input timeouts.
- **Security:**
  - Never commit SSH private keys, host IPs, usernames, or credentials. Saved host profiles in `HostProfileStore` are encrypted at rest with Android Keystore AES-256-GCM (`GLIFFENC1:`).

---

## Verification Before Finishing Changes

1. Rust unit tests: `cd rust && cargo test --workspace`
2. Rebuild Android native library (whenever Rust changes): `./scripts/build_rust.sh release`
3. Android unit tests & debug APK: `JAVA_HOME=/home/shilai_li/.local/share/mise/installs/java/21.0.2 ./gradlew testDebugUnitTest assembleDebug`
4. On-device check (when PICO headset is connected): `pico-cli app install app/build/outputs/apk/debug/app-debug.apk --replace --device <serial>`
