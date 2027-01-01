# Contributing to KitePlayer

KitePlayer is a Kotlin Multiplatform media player: one Kotlin engine, with containers, codecs and
platform output arriving through a service interface. The FFmpeg backend in `kiteplayer-ffmpeg` is
one implementation of that interface, built on the sibling KiteFFmpeg library.

Open work lives in GitHub Issues. There is no private planning file, and a change starts with an
issue.

## Ground rules

These are not style preferences. Each one exists because ignoring it cost someone a day.

- **Red first, always.** Write the failing test, run it, watch it fail at the line you predicted,
  fix it, watch it pass, then break the fix and watch it go red again. A test that was never seen
  red proves nothing.
- **A claim carries the strength of its evidence and no more.** Compilation is not support. A
  source-set declaration is not support. A laptop green is not a device green. A simulator green is
  not a device green. A cached up-to-date build proves only that the cache is not red; gates
  rerun for real. When code, artifacts, docs and measurements disagree, the weakest result is the
  truth.
- **No em dashes in any file**: code, comments, Markdown, or commit messages. The gate scans for
  them.
- **No new dependency without asking first**: not a library, not a plugin, not a Kotlin
  Toolchain or Kotlin bump, not a GitHub Action. C or shader source we author ourselves is fine.
- **A design act is its own commit.** Deciding a public API shape and executing it never happen in
  the same commit.
- **Explicit API mode is on in every module.** Any public API change regenerates the ABI dumps in
  the same commit: `./kotlin do updateAbi` for the JVM dumps, `./kotlin do updateAndroidAbi` for
  the Android dumps after `./kotlin build -p android`, and `./kotlin do updateKlibAbi` for the klib
  dumps after a `./kotlin build` of every platform. `kiteplayer-rt` and `kiteplayer-carplay` have klibs only, so
  their klib dumps have their own command: `./kotlin do updateKlibOnlyAbi`.
- **A published artifact that grows more than ten percent fails CI.** The check is
  `./scripts/check-artifact-size.sh`, against `artifact-size-baseline.txt`. When the growth is
  intended, run the script with `--update` and commit the baseline with the change. Put the old
  and new numbers in the commit message.
- **The web modules stay within their gzipped budgets.** `./scripts/check-web-size.sh` measures
  `kite.wasm` and `kite.mjs` from the pinned KiteFFmpeg web zip, and the worker binary from
  kiteplayer's own web zip, against the budgets at its top. A KiteFFmpeg pin, or player code, that
  grows a module past its budget raises the budget in the same commit, with both numbers in the
  commit message.
- **When the tree contradicts an issue or a document, stop and say so.** Do not improvise the
  document back into truth. Prose drifting from the tree is this project's measured failure mode.
- **Size estimates rot the same way claims do.** An estimate made behind a blocker is a guess about
  what the blocker hides. Re-size when the blocker falls.
- **After any task**: re-read every changed file once, run the gate tier the changed paths select,
  then commit.
- Before you file a finding, search the trackers of both KitePlayer and KiteFFmpeg: open and
  closed issues, with their comments. File it only when no issue covers it yet.

### House Kotlin style, when a task leaves a choice

Sealed transactional outcomes over thrown control flow. Structured finalizer scopes over
hand-paired cleanup. Ownership-aware lease APIs over raw handles. Inline plane iteration over
per-pixel calls. Checked-size helpers over bare arithmetic. Resource ledgers over close-and-hope.

Style is guidance. It is never a task of its own.

### Value types that grow

A data class cannot gain a property without a binary break. Its constructor, its `copy` and its
`componentN` functions are part of the binary interface, and Kotlin does not allow a second `copy`
beside the generated one. So a public type that can gain a property is a plain class, not a data
class. This rule applies to the service interface in the `spi` package too. These types are plain
classes:

- What the player reports: `PlayerSnapshot`, `Progress`, `LiveWindow`, `PlaybackStats`, `PlayerMemento`,
  `Tracks`, `TrackInfo`, `KeptTracks`, `KeptTrack`, `StreamVariant`, `Chapter`, `Marker`, `HlsDateRange`, `HlsSessionData`, `SubtitleTiming`, `DashEvent`,
  `Scte35Splice`, `InterstitialPlayback`, `PeriodStart`, `MediaEdition`, `MediaProgram`, `CameraAngle`,
  `MediaInspection`, `InspectedRun`, `VideoProjection`, `Stereo3dLayout`, `AudioOutputDevice`, `AudioRoute`, `SourceRefusal`, `ThumbnailSet`,
  `LoudnessResult`, `MeasuredLoudness`, `SubtitleFile`, `SubtitleLines`, `MediaSessionState`, `PlayerControlsSnapshot`, `PlayerControlsOption`,
  `PictureColors`, `DownloadProgress`, `DownloadedItem`, `DownloadEntry`, `PlaylistEntry`, `PlaylistContents` and `LibraryRequest`.
- What a caller passes in: `MediaItem`, `LiveLimits`, `CaptionServiceInfo`, `ViewerRules`, `RecordingOptions`, `DrmConfig`, `LinkedFile`, `AudioSource`, `SubtitleSource`,
  `ThumbnailSource`, `CoverSource`, `FileGrowth`, `PlayerControlsButton`,
  `PlayerControlsIcon`, `PlayerControlsNote`, `PlayerControlsOptions`, `PlayerControlsRow`, `PlayerControlsShortcut`, `PosterOptions`, `KitePlayerControlsButton`, `PlayerConfig`, `Backends`, `AudioConfig`, `DownmixConfig`,
  `EqualizerSettings`, `EqualizerFilter`, `AudioSettings`, `SubtitleConfig`, `QueueConfig`, `BufferPolicy`, `IoCachePolicy`,
  `NetworkConfig`, `CmcdConfig`, `NetworkRecovery`, `ExternalClockPolicy`, `ResumeRewind`, `ViewerCheck`, `MeteredLimits`, `StartQuality`, `WatchEntry`, `MediaMirror`, `MediaPart`, `MediaFingerprint`, `SubtitleQuery`, `SubtitleChoice`, `WatchHistoryRules`, `DemuxPolicy`, `VariantFit`,
  `HttpReaderPolicy`, `DownloadSelection`, `DownloadRequest`,
  `DownloadRules`, `DownloadConditions`, `AdOptions`, `DashUrlPolicy`, `VideoAdjustments`, `VideoColorMatrix`, `VideoTransform`, `RenderQuality`,
  `SphericalView`, `SubtitleStyleOverride`, `InterruptionPolicy`, `MediaNotificationOptions`,
  `MediaNotificationLabels`, `MediaNotificationAction`, `FloatingWindowOptions`,
  `FloatingWindowLabels`, `AudioFades`, `LoopRounds`, `MediaFolderEntry`, `MediaFolderOptions`, `NetworkProxy`, `PostSpec`, `PostSwitches`, `LibraryNode`, `LibraryLoad.Loaded`,
  `LibraryLoad.Failed`, `LibraryPick.Queue`, `LibraryPick.Refused` and `CarPlayLabels`.
- The service interface: `PlayerStreamInfo`, `StreamReplayGain`, `AudioFormat`, `AudioSinkEvent.FormatChangeRequested`, `ColorSpaceInfo`, `OpenContext`, `SourceEdition`,
  `SourceEditionPart`, `SourceRun`, `SourceRuns`, `StreamDivergence`, `SubtitleOverlay`, `ShownSample` and
  `TypesetFrame`.
- Subtitle cues: `SubtitleCue.Text`, `SubtitleCue.Bitmap`, `CueStyle`, `CueLayout`, `CueRegion` and
  `BitmapRegion`.
- The DASH model of `kiteplayer-adaptive`: `DashManifest`, `DashPeriod`, `DashAdaptationSet`,
  `DashRepresentation`, `DashSegmentTemplate`, `DashSegmentList`, `DashSegmentBase`,
  `DashSegmentUrl`, `DashSegmentPlan`, `DashBaseUrl` and `DashBaseUrls`.
- The results of `kiteplayer-ffmpeg`: `Thumbnail` and `Waveform`.

Each of these classes has this shape:

- A public primary constructor with `public val` parameters, and the same defaults as before.
- Hand-written `equals`, `hashCode` and `toString`. `toString` prints `Name(field=value, ...)`, as a
  data class does, so logs keep their format. A type that hides a value in its text, as `MediaItem`
  hides the credentials of an address, keeps its own `toString`.
- A hand-written `copy` with one parameter for each property, each with the current value as its
  default. When the constructor declares `@Throws`, `copy` declares it too.
- No `componentN` functions, so these types do not destructure.

When one of these classes gains a property, follow these steps:

1. Add the property as the last constructor parameter, with a default.
2. Add the same parameter as the last parameter of `copy`, with the current value as its default.
3. Keep the old constructor and the old `copy` as members marked
   `@Deprecated(level = DeprecationLevel.HIDDEN)` when the last release has that shape. Otherwise
   change the hidden member that is already there. Each one keeps its old defaults and calls the new
   member. `scripts/check-hidden-shapes.py` compares the hidden members with `released-shapes.txt`,
   the shapes of the last release. The release commit writes that file again with `--write`.
4. Add the property to `equals`, `hashCode` and `toString`.

The ABI checks then report only added members, with one exception: in the JVM and Android dumps the
old `copy` gains the `synthetic` flag, because Kotlin compiles a hidden member that way. Compiled
callers still link to a synthetic method, so this is not a break.

A value that cannot grow stays a data class:

- Sizes, points, crops and insets: `VideoSize`, `PictureCrop`, `PictureOrientation`, `PicturePoint`,
  `CueInsets`, `SubtitleSafeArea`, `DashTiles`, `MediaClip`, `OverlayImage`, `StyledSpan` and
  `TimedWarning`.
- Records whose fields a specification fixes: `DisplayPrimaries`, `HdrStaticMetadata`,
  `Vp9CodecConfiguration`, `DolbyVisionInfo`, `DashTimelineEntry`, `DashUtcTiming` and the cases of
  `ProjectionKind`.
- The cases of a sealed type that each describe one occurrence, choice or status: every case of
  `PlayerEvent`, `PlaybackWarning`, `PlaybackError`, `TrackChange`, `RendererEvent`,
  `AudioSinkEvent`, `HwdecPolicy`, `HwdecStatus`, `SleepTimer`, `FrameShape`, `ProbeDepth` and
  `KitePlayerAvailability`, except `AudioSinkEvent.FormatChangeRequested`. A new fact about an
  occurrence becomes a new case, which adds members only.

`data-class-allowlist.txt` lists every public data class that stays. `./kotlin check dataClasses`
reads the committed ABI dumps and fails when a public class that destructures is not on the list.
A new public type follows the same split. When a new type stays a data class, add it to the list
with its reason in the same commit.

### What we may and may not copy

- KitePlayer ships under a permissive licence. The GPL and LGPL players checked out under
  `vendor/` are **study only**. Designs, algorithms and thresholds are facts and may be restated.
  Source text is expression, and a Kotlin transliteration inherits its licence. Never
  transliterate, and never name a study-only source in a comment as the origin of an
  implementation.
- Android's own media libraries are permissively licensed and may be ported directly, with credit
  in `NOTICE`.
- The `ffmpeg` and `ffprobe` binaries as test oracles are always fine. Differential testing
  compares outputs, never source.

## Getting a build

The repository builds with the Kotlin Toolchain. The `./kotlin` wrapper (`kotlin.bat` on Windows)
downloads the toolchain, its JDK and Kotlin/Native on first use. `project.yaml` lists the modules,
and each module describes itself in its `module.yaml`. Common settings live in the
`*.module-template.yaml` files at the root, and dependency versions in `libs.versions.toml`.
`build-plugins/` holds this repository's own build plugins, such as the C build of the audio ring
(`kitert-c`) and the ABI check (`abi-check`). `kar-publish` makes the Kotlin Archives of a release. It is a
copy of [kar-publish](https://github.com/yuroyami/kar-publish) 0.1.0: do not edit the copy.

```bash
./kotlin build -m kiteplayer-core -p jvm      # one module, one platform
./kotlin test -m kiteplayer-core -p macosArm64
./kotlin check abi kitertCoupling dataClasses  # the named checks
./kotlin show modules                          # every module and its platforms
```

- Set `ANDROID_HOME` to an Android SDK. The toolchain does not read `sdk.dir` from
  `local.properties`. Without `ANDROID_HOME` it uses the default SDK folder of the platform.
- JDK 21 on `PATH`, only for the Gradle builds under `verification/`: the two consumer projects and
  the Android device tests.
- Always name the platforms with `-p` for `./kotlin test`. Without it, a macOS host also tries to
  run the Linux and Windows test binaries.
- To build against a local build of a dependency, such as KiteFFmpeg, add `mavenLocal` to the
  `repositories` of `library.module-template.yaml` for that session only.
  `./scripts/check-dependency-hygiene.sh` fails while it is there, so it cannot reach a commit.
- Test fixtures are generated, not committed: run `./scripts/testmedia.sh` before any real-media
  suite. It records the encoder version in the manifest and warns when it differs from the recorded
  series. `TESTMEDIA_STRICT_FFMPEG=1` turns that warning into a refusal for version-sensitive work.
  A clip the ffmpeg on PATH cannot make at all is skipped with its reason, listed under `skipped:`
  in the manifest, and the test that reads it skips naming that reason. Today that is only the
  fragmented TTML clip, which needs ffmpeg 9.

## The gate before every commit

Three tiers, selected by which paths changed, never by how confident you feel. Say which tier you
ran and which rule selected it.

### Tier 1, every change without exception, seconds

```bash
./scripts/check-gate.sh tier1
```

The aggregate runs the coupling and ABI checks and the core and subtitle JVM tests, builds and
executes plain C tests, then runs the render audit, source discipline and tracked-file em dash scan.
Stage new files before the final gate so the scan includes them. It handles the scan's expected
no-match exit code without suppressing errors.

Tier 1 cannot catch data races, wrong-architecture archives, real-media regressions, or anything
about a target it did not build.

### Tier 2, roughly 10 to 15 minutes

Selected by any of: files under `native/` or `build-plugins/`, any `.def` file, any `module.yaml`
or `plugin.yaml`, any `*.module-template.yaml`, any version catalog, any Kotlin under a platform
source folder (`src@<platform>`), or the completion of any major piece of work.

Contents: Tier 1, plus `./scripts/testmedia.sh` first, the build logic tests, the macOS host
suites, the iOS simulator view suite, the sanitizer and interpose C runs, the desktop JVM suites,
the web suites, `./scripts/linux-tests.sh`, `./scripts/linux-jvm-tests.sh`, the Windows link
check, cross-compile spot checks, and the sample run over the house clips plus a nonexistent path.

```bash
./scripts/check-gate.sh tier2
```

Run the aggregate script, not a hand-written list of modules. It is the maintained command list
for a local macOS arm64 host and stops on the first failure. `--dry-run` prints the steps and
commands without running checks. After resolving an environment failure, `--from=STEP` resumes at
that named step; retain the earlier successful logs and rerun affected steps if sources changed.
A resumed run reports its partial coverage. The toolchain reuses unchanged outputs. Tier 2 also checks
publication metadata and dependency hygiene, and builds and runs the libass C suites in plain and
sanitizer configurations (the driver suite needs Homebrew's libass and says SKIPPED without it).
The two libass suites that need no libass also run on wasm32 under Node, where `size_t` is 32 bits.
Docker must be running, an iOS
simulator runtime must be installed, and the libass module wants the sibling KiteFFmpeg checkout's
`native-libs/deps/*/ass-chain` installs; without the sibling, the module downloads the chains from
the KiteFFmpeg release pinned in `kiteplayer-libass/ass-chain.sha256`. The Linux execution check
needs nothing from the sibling: the published Linux klibs carry FFmpeg themselves. The module's web half links
`kiteass.mjs` with emscripten, so `emcc` must be on PATH (`brew install emscripten`) for the web
step and for a publish.
The interop tests of `kiteplayer-srt` start libsrt's `srt-live-transmit` as the sender, so it
must be on PATH (`brew install srt`) for the macOS host and desktop JVM steps.
The Samba tests of `kiteplayer-smb` start a private `smbd` on a free loopback port, so Samba must
be installed (`apt-get install samba`) for them to run; without it they say so and skip. The NFS
tests of `kiteplayer-nfs` start a private NFS-Ganesha and, when nothing listens on port 111,
`rpcbind`. Both need root, so on another account they run through `sudo -n`; install
`nfs-ganesha-vfs` and `rpcbind` (Linux only) for them to run, and stop any NFS server or packaged
Ganesha service that already holds NFS in the port mapper.
The sample smoke uses the four original house clips; the format-matrix suites cover the wider set.
The web step runs `python3 scripts/web-tests/run.py`: wasm in Node and in headless Chrome, and
Kotlin/JS in Node, with the network and subtitle modules in Chrome too. `./kotlin test -p wasmJs` gives a module only 30 seconds in the browser, which is too
short for the larger modules. Windows links do not claim Windows execution.
CI runs those environments separately. Distribution-only integration checks remain additional
checks for changes to published dependency metadata or automatic provider discovery. After a
release, `./scripts/verify-central-consumer.sh` builds the README's install lines from Maven Central
in a Gradle consumer project with an empty Gradle cache, and a weekly CI workflow runs the same
script.

Between two releases the version in `library.module-template.yaml` ends in `-dev`, such as
`0.5.0-dev`, so a local publish never has the name of a release. The release commit takes the suffix
off, and the first commit after the tag sets the next version. `scripts/check-version.py` fails when
that step is forgotten. The README and `Package.swift` keep the number of the last release until the release commit.

The Kotlin Toolchain has no instrumented Android tests. `./scripts/run-device-tests.sh` runs the
device tests in `<module>/android-device-test`, with the shared tests of that module, on a connected
device or emulator. It publishes the modules to Maven Local, copies them into
`build/verification-maven`, and runs them through the Gradle build in `verification/device-tests`.
With more than one device connected, set `ANDROID_SERIAL` to the serial of the one to use.
Otherwise the tests install on every device.

### Tier 3

Everything in Tier 2, plus a supervised device run. Selected by changes to the real-time render
path or the ring handoff.

### Long runs, which a person starts

- `scripts/random-buttons.sh 1-500` presses random buttons of a player on the clips of `testmedia/`, for
  as many seeds as you give. Tier 2 runs eight seeds of it. A failure names the seed and the shortest list of
  calls found that still fails (#1839).
- `scripts/memory-level.sh 480` plays the clips of `testmedia/` one after another for eight hours, and fails when
  the second half of the run holds clearly more memory, open files or threads than the first. Each minute writes one
  line. Tier 2 plays 240 items (#1817). There is no form for an Android phone yet.

### Reading a gate result honestly

- `./kotlin ... | tail` reports the exit code of `tail`, not of the build. Pipe to a file and read
  the file, or check the exit code that the run itself returned.
- A sample miss on a loaded machine that passes on two quiet reruns is recorded as a load
  observation, not rerun until green.

## What "plays all formats" means here

The conformance matrix is the set of clips `scripts/testmedia.sh` generates, plus the matrix tests
that drive them. It is one measured claim against that matrix, on every platform that advertises
playback, and it means nothing more than that.

Size tiers are measured per target at release time. No size is promised before it is measured.

## Pull requests

- One change per pull request, with tests where the change is testable.
- A change that makes an entry under Unreleased in `CHANGELOG.md` untrue also edits that entry.
  `scripts/check-changelog.py` fails when the section names the worker protocol or the KiteFFmpeg
  version twice.
- The gate tier your changed paths select must pass, and the pull request says which tier that was.
- New public API needs KDoc, and the ABI dump regenerated in the same commit.
- A commit that fixes an issue says `Fixes #n` in its body, not its subject.
