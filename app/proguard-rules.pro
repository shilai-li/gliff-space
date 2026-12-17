# Keep JNI bridge methods and callback signatures invoked from libgliff_space_core.so
-keep class com.gliff.space.core.NativeBridge { *; }
-keep interface com.gliff.space.core.SessionCallback { *; }
-keep class * implements com.gliff.space.core.SessionCallback { *; }

# Keep PICO Spatial SDK public/internal reflective contracts and Android/layout entrypoints
-keep class com.pico.spatial.** { *; }
-keep class com.gliff.space.GliffApplication { *; }
-keep class com.gliff.space.GliffApplicationKt { *; }
-keep class com.gliff.space.MainActivity { *; }
-keep class com.gliff.space.input.GliffKeyCaptureService { *; }
-keep class com.gliff.space.video.DesktopSurfaceView { *; }
-keep class com.gliff.space.video.CursorOverlayView { *; }
