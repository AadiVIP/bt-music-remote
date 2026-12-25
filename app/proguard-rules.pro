# Protocol data classes are parsed by name in helper paths.
-keep class com.nhg.btmusic.protocol.** { *; }

# Keep Kotlin coroutine debug metadata harmless for release builds.
-dontwarn kotlinx.coroutines.**

# Strip verbose logging from release builds.
-assumenosideeffects class android.util.Log {
    public static int v(...);
    public static int d(...);
    public static int i(...);
}
