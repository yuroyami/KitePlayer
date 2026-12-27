# Discovery metadata names these classes. Preserve names and the provider constructor.
-keepnames interface io.github.yuroyami.kiteplayer.spi.MediaIoResolverProvider
-keep class io.github.yuroyami.kiteplayer.network.KtorMediaIoResolverProvider { <init>(); }
# OkHttp names other TLS libraries and GraalVM, which it uses only where an app brings them.
-dontwarn com.oracle.svm.core.annotate.**
-dontwarn org.bouncycastle.jsse.**
-dontwarn org.conscrypt.**
-dontwarn org.graalvm.nativeimage.**
-dontwarn org.openjsse.**
