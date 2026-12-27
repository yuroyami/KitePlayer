# The player prints these class names in its warnings, its errors and its diagnostics (#1127).
-keepnames class io.github.yuroyami.kiteplayer.PlaybackError$*
-keepnames class io.github.yuroyami.kiteplayer.PlaybackWarning$*
-keepnames class * implements io.github.yuroyami.kiteplayer.spi.VideoRenderer
-keepnames class * implements io.github.yuroyami.kiteplayer.spi.OutputBackend
# KitePlayer reads enums by name, and the JDK asks for values() by reflection to do it.
-keepclassmembers enum io.github.yuroyami.kiteplayer.** {
    public static **[] values();
    public static ** valueOf(java.lang.String);
}
