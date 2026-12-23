# Capabilities

Built from the code by `scripts/capabilities.py`; do not edit by hand. CI fails when it
differs from the module files and the renderers (#926). The README's platform section says
what each platform means for an app, and links here for the full picture.

## Modules and platforms

A tick is every target of the platform; otherwise the cell names the targets the module builds for.

| Module | Android | Desktop JVM | iOS | macOS | tvOS | watchOS | Linux | Windows | Android Native | Web (wasmJs) | JS |
| --- | :---: | :---: | :---: | :---: | :---: | :---: | :---: | :---: | :---: | :---: | :---: |
| `kiteplayer` | ✓ | ✓ | ✓ | ✓ | ✓ |  | ✓ | ✓ | androidNativeArm32, androidNativeArm64, androidNativeX64 | ✓ | ✓ |
| `kiteplayer-adaptive` | ✓ | ✓ | ✓ | ✓ | ✓ | ✓ | ✓ | ✓ | ✓ | ✓ | ✓ |
| `kiteplayer-analysis` | ✓ | ✓ | ✓ | ✓ | ✓ | ✓ | ✓ | ✓ | ✓ | ✓ | ✓ |
| `kiteplayer-audioviz` | ✓ | ✓ | iosArm64, iosSimulatorArm64 | ✓ |  |  |  |  |  | ✓ | ✓ |
| `kiteplayer-carplay` |  |  | iosArm64, iosSimulatorArm64 |  |  |  |  |  |  |  |  |
| `kiteplayer-compose` | ✓ | ✓ | iosArm64, iosSimulatorArm64 | ✓ |  |  |  |  |  | ✓ | ✓ |
| `kiteplayer-compose-interop` | ✓ | ✓ | iosArm64, iosSimulatorArm64 | ✓ |  |  |  |  |  | ✓ | ✓ |
| `kiteplayer-compose-ui` | ✓ | ✓ | iosArm64, iosSimulatorArm64 | ✓ |  |  |  |  |  | ✓ | ✓ |
| `kiteplayer-compose-video` | ✓ | ✓ | iosArm64, iosSimulatorArm64 | ✓ |  |  |  |  |  | ✓ | ✓ |
| `kiteplayer-core` | ✓ | ✓ | ✓ | ✓ | ✓ | ✓ | ✓ | ✓ | ✓ | ✓ | ✓ |
| `kiteplayer-ffmpeg` | ✓ | ✓ | ✓ | ✓ | ✓ |  | ✓ | ✓ | androidNativeArm32, androidNativeArm64, androidNativeX64 | ✓ | ✓ |
| `kiteplayer-io` | ✓ | ✓ | ✓ | ✓ | ✓ | ✓ | ✓ | ✓ | ✓ | ✓ | ✓ |
| `kiteplayer-libass` | ✓ | ✓ | ✓ | ✓ | ✓ |  | ✓ | ✓ | androidNativeArm32, androidNativeArm64, androidNativeX64 | ✓ | ✓ |
| `kiteplayer-media3` | ✓ |  |  |  |  |  |  |  |  |  |  |
| `kiteplayer-network` | ✓ | ✓ | ✓ | ✓ | ✓ | ✓ | ✓ | ✓ | ✓ | ✓ | ✓ |
| `kiteplayer-nfs` | ✓ | ✓ | ✓ | ✓ |  |  |  |  |  |  |  |
| `kiteplayer-output` | ✓ | ✓ | ✓ | ✓ | ✓ | ✓ | ✓ | ✓ | ✓ | ✓ | ✓ |
| `kiteplayer-rt` |  |  | ✓ | ✓ | ✓ | ✓ | ✓ | ✓ | ✓ |  |  |
| `kiteplayer-smb` | ✓ | ✓ | ✓ | ✓ |  |  |  |  |  |  |  |
| `kiteplayer-srt` | ✓ | ✓ | ✓ | ✓ |  |  |  |  |  |  |  |
| `kiteplayer-subtitles` | ✓ | ✓ | ✓ | ✓ | ✓ | ✓ | ✓ | ✓ | ✓ | ✓ | ✓ |
| `kiteplayer-view` | ✓ | ✓ | ✓ | ✓ | ✓ | ✓ | ✓ | ✓ | ✓ | ✓ | ✓ |
| `kiteplayer-view-bindings` | ✓ | ✓ | ✓ | ✓ | ✓ |  | ✓ | ✓ | androidNativeArm32, androidNativeArm64, androidNativeX64 | ✓ | ✓ |

## Video renderers

What each renderer says it does, which is what the engine reads to warn an app that a
setting has no effect. `VideoRenderer` applies picture controls unless a renderer says
otherwise. It shows no HDR and no 360 degree view, and mixes no frames for smooth motion,
unless it says it does. It applies render quality settings unless it says otherwise, and draws
no 3D anaglyph unless it says it does.

| Renderer | Module | Source folder | Picture controls | Gamma | HDR on an HDR screen | 360 degree video | Smooth motion | Dolby Vision on the GPU | Render quality settings | 3D as anaglyph |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| `KiteVideoRenderer` | `kiteplayer-compose-video` | `threaded` | yes | yes | no | yes | on Android, when the display reports its refresh rate | no | yes | except on Android |
| `WebKiteVideoRenderer` | `kiteplayer-compose-video` | `wasmJs` | yes | yes | no | yes | no | no | yes | no |
| `AndroidGpuImageVideoRenderer` | `kiteplayer-output` | `android` | yes | yes | no | no | when the display reports its refresh rate | no | yes | no |
| `AndroidSurfaceVideoRenderer` | `kiteplayer-output` | `android` | only without a MediaCodec target | only without a MediaCodec target | when the screen and the stream allow | yes | no | no | no | no |
| `MetalVideoRenderer` | `kiteplayer-output` | `appleNotWatch` | yes | yes | when the screen and the stream allow | yes | when the display reports its refresh rate | yes | yes | no |
| `SampleBufferVideoRenderer` | `kiteplayer-output` | `appleNotWatch` | no | no | when the screen and the stream allow | no | no | no | no | no |
| `AwtCanvasVideoRenderer` | `kiteplayer-output` | `jvm` | no | no | no | yes | no | no | no | no |
| `AppKitVideoRenderer` | `kiteplayer-output` | `macosArm64` | yes | yes | no | no | no | no | no | no |
| `UIKitVideoRenderer` | `kiteplayer-output` | `uikit` | yes | yes | no | no | no | no | no | no |
| `WebCanvasVideoRenderer` | `kiteplayer-output` | `wasmJs` | no | no | no | no | no | no | no | no |

## Formats on the web

Which clips of the format tests play in headless Chrome, from the output of the web job of CI,
which fails when a row changes (#1166). A clip that plays gives pictures or sound, seeks and
goes on. Every other platform plays all of them.

| Format | Clip | Plays on the web |
| --- | --- | --- |
