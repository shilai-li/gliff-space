# Keep JNI bridge methods and callback signatures invoked from libgliff_space_core.so
-keep class com.gliff.space.core.NativeBridge { *; }
-keep interface com.gliff.space.core.SessionCallback { *; }
-keep class * implements com.gliff.space.core.SessionCallback { *; }
