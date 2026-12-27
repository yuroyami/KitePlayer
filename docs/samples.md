# Sample apps

The desktop, Android and iOS sample apps open on the audio visualizer with five songs by Skullbeatz
(under CC BY-SA 3.0, credited in [the media folder](../kiteplayer-sample-shared/media/README.md)):

```bash
./kotlin run -m kiteplayer-sample-desktop
```

```bash
./kotlin run -m kiteplayer-sample-android    # with more than one device, add --device-id <serial>
```

```bash
./kotlin run -m kiteplayer-sample-ios -p iosSimulatorArm64
```

The repository builds with the Kotlin Toolchain: the `./kotlin` wrapper downloads it on first use.
`kiteplayer-sample` is a native macOS app: `./kotlin run -m kiteplayer-sample -- <media file> --window`
plays a file in a window. `kiteplayer-sample-web` plays a clip through `KiteVideo` on a Compose web
page: `./kotlin run -m kiteplayer-sample-web`. Open it with `?probe` to measure what a frame costs
there. `kiteplayer-sample-level` plays a file and prints the level of its sound:
`./kotlin run -m kiteplayer-sample-level -- <media file>`.

To work on KitePlayer itself, start with [CONTRIBUTING.md](../CONTRIBUTING.md).
