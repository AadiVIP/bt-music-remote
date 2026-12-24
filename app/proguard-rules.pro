# Protocol data classes are parsed/reflected by name in some helper paths.
-keep class com.nhg.btmusic.protocol.** { *; }

# Keep Kotlin coroutine debug metadata harmless for release builds.
-dontwarn kotlinx.coroutines.**
