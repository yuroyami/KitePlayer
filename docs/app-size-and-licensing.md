# App size and licensing

A part marked *(not released yet)* is in the `main` branch only, and the next release brings it.

## Size

KitePlayer puts FFmpeg and libass into your app as native code:

- On Android, they add about 21 MB per ABI before compression (18.6 MB for FFmpeg and 2.6 MB for
  libass, measured on `arm64-v8a`).
- On the desktop JVM, KiteFFmpeg 0.10.0 has one jar of 10 to 12 MB for each of five platforms, and
  the default dependency brings all of them, 55 MB together. The libass jar adds about 6 MB. An
  installer for one platform needs only one of the five jars (see below).
- On the web, the page downloads about 2.27 MB for the codec module and 1.30 MB for the worker
  player, with gzip.

### One desktop platform only

To ship one desktop platform, leave out the module that brings all five and add the one you need. In
Gradle, for a Mac with Apple silicon:

```kotlin
dependencies {
    implementation("io.github.yuroyami:kiteplayer:<version>") {
        exclude(group = "io.github.yuroyami", module = "kiteffmpeg-desktop-natives")
    }
    implementation("io.github.yuroyami:kiteffmpeg-natives-macos-arm64:0.10.0")
}
```

The other names end in `macos-x64`, `linux-x64`, `linux-arm64` and `windows-x64`. Exclude the module
from every KitePlayer dependency that brings it, and use the KiteFFmpeg version that your KitePlayer
version names. The five jars are *not released yet* for KitePlayer: 0.4.0 uses KiteFFmpeg 0.6.0.

## Licensing

KitePlayer itself is Apache-2.0. FFmpeg, LAME, FriBidi and, on Windows, GNU libiconv use the LGPL,
and the artifacts link them statically. LAME, the MP3 encoder, is in every build except the web
one. The FFmpeg of the Windows build also compiles a part of mingw-w64's `dxva.h`, under the LGPL
too. An app that ships them has three duties:

| Duty | How to meet it |
| --- | --- |
| Say that the app uses them, under the LGPL | Ship a notice with the license texts. The JVM and Android artifacts carry the texts under `META-INF/licenses/`. For a native app, take the texts from the sources listed in [NOTICE](../NOTICE). |
| Make their source available to your users | Point to the source listed in KiteFFmpeg's `NOTICE` and in this repository's [NOTICE](../NOTICE). |
| Let users relink against a modified copy | Publish your object files, or give a written offer for them. |

The other components (dav1d, libopus, libvpx, zlib, libass, HarfBuzz and FreeType) use permissive
licenses that only ask for their notices. [NOTICE](../NOTICE) has the full list, with the license of
each component. KiteFFmpeg's
[licensing guide](https://yuroyami.github.io/KiteFFmpeg/licensing/) explains the static linking
case in detail.
