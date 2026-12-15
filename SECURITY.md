# Security Policy

## Why this matters here

KitePlayer plays media that it does not control. It reads files and network streams (HTTP, HLS,
DASH, RTSP and other protocols), parses playlists, manifests and subtitles, and hands the media
to native code: FFmpeg through KiteFFmpeg, and libass for ASS and SSA subtitles. A crafted file,
stream or server answer runs through that code inside your app's process. If your app plays
media from users or from the network, treat playback bugs as security bugs.

Many such bugs are in a library below KitePlayer:

- FFmpeg and the other libraries inside KiteFFmpeg: report them to
  [KiteFFmpeg](https://github.com/yuroyami/KiteFFmpeg/security), whose
  [security policy](https://github.com/yuroyami/KiteFFmpeg/blob/main/SECURITY.md) covers them.
- Bugs in FFmpeg itself also go to the [FFmpeg security process](https://ffmpeg.org/security.html).

When you are not sure which project a bug belongs to, report it here. We move it.

## Reporting a vulnerability

Please **do not open a public issue** for a suspected vulnerability (a crash on malformed input,
memory corruption, a request sent to an unexpected host, a check that can be bypassed, and so on).

Instead, use **GitHub private vulnerability reporting**:
[github.com/yuroyami/KitePlayer/security/advisories/new](https://github.com/yuroyami/KitePlayer/security/advisories/new)
("Report a vulnerability" on the repository's Security tab).

Include if you can:

- the KitePlayer and KiteFFmpeg versions, and the platform,
- a minimal file, stream or server that reproduces it, and how the player opens it,
- the crash output (stack trace, ASan report if available).

You should get an acknowledgment within a week. Please allow a fix to land before you disclose
it publicly. We credit reporters in the advisory unless you prefer otherwise.

## Supported versions

KitePlayer has not reached 1.0. It is published on Maven Central under the group
`io.github.yuroyami`. A published artifact cannot be withdrawn, so a security fix reaches users as
a new version, never as a correction to an old one. There are no maintained release branches.
Fixes land on `main` and ship in the next release.

| Version | Supported |
|---|---|
| The latest KitePlayer release on Maven Central | Yes. A fix ships in the next release. |
| Older releases | No. Update to the latest release. |
| A module that is on `main` but not in a release yet | Report it here. The fix lands before its first release. |

## Native code inside KitePlayer

- **KiteFFmpeg** brings FFmpeg and the libraries that it bundles. `libs.versions.toml` pins its
  version, and its [NOTICE](https://github.com/yuroyami/KiteFFmpeg/blob/main/NOTICE) lists those
  libraries.
- **`kiteplayer-libass`** embeds libass, HarfBuzz, FreeType and FriBidi. KiteFFmpeg builds them,
  and `kiteplayer-libass/ass-chain.sha256` pins the release assets by SHA-256.
- **`kiteplayer-rt`** is KitePlayer's own small C library for real-time audio output.

A fix in one of those libraries reaches you through a KitePlayer release that moves the pin.

## Hardening notes for integrators

- Keep KitePlayer and KiteFFmpeg up to date. FFmpeg regularly fixes parsing bugs, and a fix
  reaches you only through a new version.
- Prefer HTTPS sources where you can.
- Sandbox or isolate the process that plays fully untrusted media where your platform allows it.
