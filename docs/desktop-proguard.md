# A desktop app that ProGuard shrinks

The release tasks of Compose Desktop, such as `packageReleaseDmg` and `runRelease`, run ProGuard. It
removes and renames every class that no code names. The player finds its network reader, its file
readers and libass by names that stand in a file or in native code, so without the rules below an
`https` address has no reader, and the first call into FFmpeg fails.

Every jar of KitePlayer and of KiteFFmpeg carries its own rules at `META-INF/proguard/`, for tools that
read that folder. ProGuard and Compose Desktop do not. An Android app needs nothing: R8 reads them.

Save this as `kiteplayer.pro` in the project of the app. Rules for a module that the app does not use
do no harm.

```proguard
# kiteplayer-core
-keepnames class io.github.yuroyami.kiteplayer.PlaybackError$*
-keepnames class io.github.yuroyami.kiteplayer.PlaybackWarning$*
-keepnames class * implements io.github.yuroyami.kiteplayer.spi.VideoRenderer
-keepnames class * implements io.github.yuroyami.kiteplayer.spi.OutputBackend
-keepclassmembers enum io.github.yuroyami.kiteplayer.** {
    public static **[] values();
    public static ** valueOf(java.lang.String);
}

# kiteplayer-io
-keepnames interface io.github.yuroyami.kiteplayer.spi.MediaIoResolverProvider
-keep class io.github.yuroyami.kiteplayer.io.ResourceUriResolverProvider { <init>(); }
-keep class io.github.yuroyami.kiteplayer.io.LocalFileResolverProvider { <init>(); }

# kiteplayer-network
-keepnames interface io.github.yuroyami.kiteplayer.spi.MediaIoResolverProvider
-keep class io.github.yuroyami.kiteplayer.network.KtorMediaIoResolverProvider { <init>(); }
-dontwarn com.oracle.svm.core.annotate.**
-dontwarn org.bouncycastle.jsse.**
-dontwarn org.conscrypt.**
-dontwarn org.graalvm.nativeimage.**
-dontwarn org.openjsse.**

# kiteplayer-libass
-keepnames interface io.github.yuroyami.kiteplayer.spi.SubtitleTypesetterProvider
-keep class io.github.yuroyami.kiteplayer.libass.LibassTypesetterProvider { <init>(); }
-keepclasseswithmembernames class io.github.yuroyami.kiteplayer.libass.LibassNative { native <methods>; }

# kiteplayer-smb
-keepnames interface io.github.yuroyami.kiteplayer.spi.MediaIoResolverProvider
-keep class io.github.yuroyami.kiteplayer.smb.SmbMediaIoResolverProvider { <init>(); }

# kiteplayer-nfs
-keepnames interface io.github.yuroyami.kiteplayer.spi.MediaIoResolverProvider
-keep class io.github.yuroyami.kiteplayer.nfs.NfsMediaIoResolverProvider { <init>(); }

# kiteplayer-srt
-keepnames interface io.github.yuroyami.kiteplayer.spi.MediaIoResolverProvider
-keep class io.github.yuroyami.kiteplayer.srt.SrtMediaIoResolverProvider { <init>(); }

# KiteFFmpeg
-keep class io.github.yuroyami.kiteffmpeg.Internals {
    native <methods>;
}
-keep class io.github.yuroyami.kiteffmpeg.Internals {
    private static void onNativeLog(int, java.lang.String, java.lang.String);
}
-keep class io.github.yuroyami.kiteffmpeg.JniHandleException {
    <init>(java.lang.String);
}
-keep class io.github.yuroyami.kiteffmpeg.JniNativeException {
    <init>(java.lang.String);
}
-keep class io.github.yuroyami.kiteffmpeg.JniByteIo {
    int read(byte[], int);
    long seek(long, int);
    long size();
    boolean seekable();
    java.lang.String location();
    java.lang.String[] tags();
}
-keep class io.github.yuroyami.kiteffmpeg.JniByteOpener {
    io.github.yuroyami.kiteffmpeg.JniByteIo open(java.lang.String);
    io.github.yuroyami.kiteffmpeg.JniByteIo openRange(java.lang.String, long, long);
    void close(io.github.yuroyami.kiteffmpeg.JniByteIo);
}
-keep class io.github.yuroyami.kiteffmpeg.JniByteSink {
    int write(byte[], int);
    long seek(long);
}
-keep class io.github.yuroyami.kiteffmpeg.JniFileSink {
    io.github.yuroyami.kiteffmpeg.JniByteSink open(java.lang.String);
    int close(io.github.yuroyami.kiteffmpeg.JniByteSink, boolean);
    int delete(java.lang.String);
}
```

Then name the file in the build script of the app, and turn the optimizer off:

```kotlin
compose.desktop {
    application {
        buildTypes.release.proguard {
            configurationFiles.from(project.file("kiteplayer.pro"))
            optimize.set(false)
        }
    }
}
```

ProGuard still removes and renames classes that way, which is where the smaller size comes from. Its
optimizer, tried in the versions 7.7, 7.8 and 7.10, stops with an error on one of the player's
coroutines, and where it does not, it writes code for the player and for OkHttp that the JVM refuses
with a `VerifyError`.

`python3 scripts/verify-desktop-proguard.py` shrinks a small app with these rules and with those of
Compose Desktop, plays an `https` film with an ASS track in it, saves the playback and reads it back.
The rules for SMB, NFS and SRT follow the same pattern, but nobody has run those readers shrunk yet.
`scripts/check-proguard-rules.py` compares this page with the files in the jars.
