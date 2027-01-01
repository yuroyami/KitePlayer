# KitePlayer, for whoever works in this tree

One Kotlin engine: an actor loop, worker lanes, a quiesce handshake, a sync law and a seek
machine. Containers, codecs and platform output all arrive through the service interface in
`kiteplayer-core`'s `spi` package. The media library lives in the sibling checkout,
`../KiteFFmpeg`, and is its own repository with its own issue tracker.

`CONTRIBUTING.md` has the ground rules, the gate and the build prerequisites. This file has only
what reading the code or running the gate would not teach you.

## How work happens here

- Plans for audio visualiser patterns live in GitHub issues, like all other work. Keep
  documentation of implemented public contracts in `docs/`.
- Always work on `main`. Never create a branch, local or remote. A cloud session makes a
  `claude/...` branch by default, so commit to `main` there too. Commit locally, never push. The
  owner pushes, publishes and cuts every release.
- Commit subject is one imperative sentence about the outcome. Short prose body. No trailers.
- Every commit is authored and committed as `yuroyami <youcefsidena@gmail.com>`.
- AI use is stated in the README. AI tools, Claude among them, helped build this project, and the
  owner directs and reviews all of the work.
- Every change starts with an issue, and the commit that closes one says `Fixes #n` in its body.
- Talk to the owner in plain words. No internal codes, no jargon walls. Say what a thing means,
  not what it is. A question must be answerable by someone who has read nothing.

## Gotchas

Each line is something that bit someone. Delete a line when it stops being true.

### The gate and the tools around it

- `run-c-tests.sh` never builds anything, so on its own it proves nothing about a source change;
  run the variant's build script first, every time.
- `scripts/testmedia.sh` asks the ffmpeg on PATH what it can do rather than reading its version
  (#418). FFmpeg 6.1, which Ubuntu 24.04 and a cloud container ship, makes every clip but the
  fragmented TTML one and the fragmented encrypted MP4, which it lists as skipped in `MANIFEST.txt`; the
  tests that read them then skip, so those skips there are expected and not a regression. Its colour clips take their
  chroma siting from the encoder there instead of from `setparams`, and each one is read back.
- `./kotlin build` and `./kotlin test` compile each platform on its own. Only `./kotlin publish`
  compiles the shared folders such as `src@native` and `src@apple`, so an error there shows up at
  publish time. Run them first: `./kotlin show tasks`, pick the `compileMetadata` task names, and
  pass them to `./kotlin task`. Two known causes: a POSIX call that one platform of the folder
  declares differently (`opendir` on Android against Linux), and kitert in a folder whose platform
  set has no fragment in `kiteplayer-rt`. The toolchain commonizes kitert only for the platform
  sets of kiteplayer-rt's own folders, which is why kiteplayer-rt declares an `appleNotWatch` alias.
- `./kotlin test` skips a module or platform that has no test classes and still exits zero, so
  "the target passes" can mean "there was never anything there to run". Check that the output
  reports a test count for that exact module and platform.
- A Kotlin/Native test report gives every test a time near zero, so a test that returned early
  because it found no fixture reads exactly like one that ran. To prove a native test reads its
  media, hide the fixture once and watch it fail.
- `ci.yml` cancels the run in progress on every push, and a run takes hours. Pushing
  each commit of a long session means no run ever finishes. Hold a push until the last run is read.
  Running an older run's failed jobs again counts as a push here: it cancels the run of a newer
  commit that is in progress. Run them again only when nothing newer is running.
- A publish of many modules that takes hours instead of minutes is out of memory, not hung. The
  toolchain runs each Kotlin/Native compile in a JVM of its own, with no limit on how many run at
  once, and a 7 GB macOS runner swaps. Publish through `scripts/publish-local.sh`, which compiles
  one platform at a time first, and compile every platform in one CI job only: the publish job (#975).
- A CI job that fails with "Could not find" for an artifact that Maven Central serves may have a
  broken toolchain cache, not a network problem. GitHub evicts cache entries once a repository
  holds more than 10 GB. Delete the broken `kotlin-<family>-` entry with `gh cache delete`.
- A new CI job restores one of the four shared toolchain caches and saves none. A cache per job
  needed about 25 GB, so GitHub evicted most of them and jobs started cold (#994). The header of
  `ci.yml` lists which job saves each cache. A restore must name the same path list as the save.
- `./kotlin ... | tail` reports the exit code of `tail`. A background build once reported success
  with BUILD FAILED sitting in its own log.
- Moving or renaming the checkout breaks the prebuilt C test binaries: they carry an absolute path
  to their interpose library from link time, so every suite aborts naming the old path, which reads
  like a broken test and is a stale binary. Rebuild them; a directory move counts as a C change.
- Adding a dependency can poison Kotlin's incremental-compilation cache, and the failure names a
  standard library function and reads like a compiler bug in your own code. Run `./kotlin clean`
  and build again. A large edit across many files in one module does the same in a second shape:
  the run fails with `NoClassDefFoundError` for one of our own classes, usually a companion,
  because that class file was never written. `./kotlin clean` fixes that too.
- The js browser tests cannot run in a checkout whose path contains `#`.
  Kotlin/JS serves each test file as `/absolute/<path>`, the browser cuts that URL at the `#`, and
  the task fails with two 404 lines and no test result. The wasmJs browser tests and both Node
  runners are unaffected, and CI's path has no `#`.
- `scripts/audioviz-tests.sh survey` compiles the whole jvm test source of kiteplayer-audioviz
  first, so one compile error stops the survey before it draws anything. The report you then read
  is the previous run's, with the previous numbers. Compare the file's timestamp with the source you
  edited before you believe it.
- The survey takes tens of minutes. A second build in this checkout while it runs rewrites the
  classes under it, and the survey dies part way with a
  socket timeout or a missing class. Wait for it, or run the second build somewhere else.
- Maven Local is a publish target only (`resolve: false` in `library.module-template.yaml`). To
  build against a local KiteFFmpeg, add `mavenLocal` to that file's `repositories` for the session
  only; `scripts/check-dependency-hygiene.sh` fails while it is there. Never commit it: the same
  version string with different bytes is indistinguishable from the published one.
- `ci.yml` and `publish.yml` therefore resolve kiteffmpeg from Maven Central only. Raising the catalog's kiteffmpeg version to one Central does not serve yet turns
  CI red on the next push and makes the publish fail. The sibling reaches Central first, then this
  repository is pushed and published.
- The four Actions secrets that `publish.yml` reads are set, so it can upload. Dispatch it with the version as
  an input; it is compared against `settings.publishing.version` in
  `library.module-template.yaml` and a mismatch fails before any work. It then runs the whole of `ci.yml` on the same commit, and the upload waits for it, so a
  release run takes as long as CI plus the upload and one flaky test stops a release. The
  `release` input is on by default, so a run's deployment goes live on Central with no Publish click
  (#998); set it off only to leave it validated on the portal and press Publish there yourself.
  The attest job signs the file list before the upload job runs, and that job builds
  again on a fresh runner and stops before the upload when one byte differs from the list (#777).
  Publishing from the maintainer's machine is the five commands in the header of `publish.yml`, with the
  credentials in the `KOTLIN_TOOLCHAIN_MAVEN_CENTRAL_USERNAME`, `KOTLIN_TOOLCHAIN_MAVEN_CENTRAL_PASSWORD`,
  `KOTLIN_TOOLCHAIN_SIGNING_KEY` and `KOTLIN_TOOLCHAIN_SIGNING_KEY_PASSPHRASE` environment
  variables, and runs no tests.
- A release is a Kotlin Archive (KAR): one file for the common code and every JS, Wasm and native platform of
  a module. `build-plugins/kar-publish` is an unedited copy of github.com/yuroyami/kar-publish, and
  `scripts/publish-local.sh` calls it. `./kotlin publish mavenLocal` still writes the older format with one
  artifact for each platform, and `./kotlin publish mavenCentral` is switched off. The Kotlin Toolchain does not
  see that a KAR changed under the same version, so a second build of one version stays unseen there (#1922).
- The Kotlin Toolchain writes no `proguard.txt` into an AAR, and the Android build reads keep rules from nowhere else
  in it. `scripts/publish-local.sh` adds the file with `scripts/android-keep-rules.py` (#1927). A plain
  `./kotlin publish mavenLocal` gives an archive with no rules.

- A published module needs at least one source file in its common `src/` folder. A target with no source makes
  no klib, and its publication then fails with `FileNotFoundException` naming the missing klib.
  Compiling and testing never notice, so only a publish finds it.
- A test task that finds test classes but no test to run fails the build ("did not discover any
  tests"), on the Android host and on a native target alike. A module whose common tests are only
  abstract contract classes therefore breaks `./kotlin test -p macosArm64` for the whole repository.
  Keep one concrete test in the common `test/` folder.
- `./kotlin do updateAbi -m <module>` updates one module, and the module you edited is often not
  the only one that moved. Without `-m` it updates every module.
  Adding a member to an interface in one module changes the dump of every published module that
  implements it, because the override joins their public surface too. The host gate catches it, one
  commit later than the change.
- One unresolved KDoc link in common or JVM code fails the macOS CI job, because the Dokka plugin in `build-plugins/dokka`
  runs with warnings as errors. A link to a type in another package needs an import or the full
  name, even in an internal class. Run `./kotlin do dokka -m <module>` locally.

### Tests that fail for reasons that are not bugs

- A core test that holds a lane (`releaseDispatcher`, `rasterDispatcher`) and fails before it frees
  the lane can hang instead of failing. A looping player left open keeps the test scheduler busy
  past the one-minute `runTest` limit. Free the lane and close in a catch, as
  `HandoffReleaseDeadlineTest` does (#992).
- A visualiser fixture must outlast its render. The player hears three seconds before the first
  frame, so a six second run needs at least nine seconds of audio. A shorter fixture ends inside
  the run, every drawing answers the music stopping, and the held-tone check reports an invented
  beat in six drawings at once. The giveaway is that every drawing spikes on the same frame.
- The real-media suites fail under load with messages that read like correctness bugs, for example
  a seek landing 170 milliseconds off, or a status being Buffering when Playing was expected. They
  drive real files and wait on real time, so a busy machine samples the player before it settles.
  Two giveaways: the error changes between runs even though the seed is fixed, and a different test
  in the class fails each time. Re-run the suite alone on an idle machine before chasing one. It
  has come back green every time.
- The browser half dies under concurrent load and reports that the test process exited
  unexpectedly, naming whichever test was in flight, which reads like that test crashed. Same rule:
  re-run it alone first.
- The web tests run through `scripts/web-tests`, whose harness gives each test 25 minutes and then
  fails it by name as timed out (#726). The limit sits above every test's own `runTest` limit, so
  a slow test still fails in its own words; a module's config can lower it with `testTimeoutMs`,
  and Node reads `KITE_TEST_TIMEOUT_MS`. A test that times out keeps running in the background,
  because nothing can stop it, so read the first failure of such a run, not the last.
- `merge` and `channelFlow` collect their sources in coroutines they launch, so a collector started
  undispatched is not subscribed when its start returns. Wrapping a sink's event flow in `merge`
  lost the first device notice in `CoreAudioSinkDeviceWatchTest`. Add to such a flow with
  `onSubscription` and `transform`, which stay on the collector (#503).
- A no-replay shared flow drops what it emits before anyone subscribes. Every renderer's event flow
  is one, so a test that launches a collector and then makes the renderer emit is racing its own
  subscription: it passes on a quiet machine and times out under a full suite. Wait for the
  subscription to complete before triggering the emit, and collect into a channel rather than a
  list two threads share.
- A test whose name contains a comma compiles on the JVM and breaks every Kotlin/Native target.
  Tier 1 compiles only the JVM half, so the comma ships and the host gate finds it a commit later.
  No commas in test names.
- A test name with a space stops an Android device test APK at the dex step, because D8 takes a
  space in a method name only from minimum SDK 30. Every module with a device test puts
  `commonTest` into it, and the host tests and CI never dex, so nothing else goes red. Name the
  shared tests of those modules in camel case (#154).
- The scripted test device pulled 512 frames per wait of 10 ms, truncated from 10.67 ms, so its
  audio clock ran 6.7 percent fast and every audio-video harness test saw a sawtooth drift of up to
  40 ms. It now pulls on an exact running total. A test that needs an underrun must stall decoding
  (`stallAudioDecodeReceive`): with an honest device a slow reader makes the engine buffer while the
  ring still holds sound (#373).
- Both rings limit any sample past full scale (#504), so a ring test that labels each frame with its
  index as its sample value reads back turned-down values from the second frame on, which looks like
  a wrap or ordering bug. Label frames with values inside full scale; the ring suites use n / 2^24.
- A fake audio device pumped by the same loop that feeds the ring deadlocks when one buffer
  releases more audio than the ring has room for, and runTest then reports a test that never
  finished. After a change from 2x to 0.5x the tempo stage releases about 120 ms at once, the
  lookahead it gathered for 2x, so `AudioPlaybackSpeedTest` uses a 500 ms ring.
- A live stream that stops growing blocks `readPacket` for ever rather than failing, so a live test
  whose fix is broken hangs instead of going red. Give it a watchdog that calls the source's
  `interrupt()` at its deadline, as the multi-Period live test does.
- A state flow's `first { }` samples the current element before it waits, so a test that seeks and
  then waits for "the position advanced" can match the reading from before the seek and return
  instantly, proving nothing. Wait for a reading that reflects the new position first.
- The iOS simulator run of `kiteplayer-ffmpeg` fails every test that drives the whole player, and
  the VideoToolbox test. These are artifacts of how the simulator spawns a process, not bugs: the
  CoreAudio output unit does not initialise, and VideoToolbox gives no hardware frame. That was
  eight tests on 2026-09-23 (#155).
- Television simulator tests cannot run on a developer Mac at all, for a missing runtime rather
  than a missing SDK, so the aggregate all-tests task can never pass there. Name targets
  explicitly.
- Kotlin/Native creates and then permanently disables the Linux test tasks on a macOS host, so
  naming them is green by definition. Linux evidence is the container script or the CI Linux job.
  Windows native evidence on a Mac is a link claim only.
- The audioviz render harness hands frames straight to a drawing. The surface first slows the
  reading down with `CalmReading`, so a reduced-motion test must wrap its source in it. Without
  that, the drawings that read smooth values look undamped and the test measures nothing.
- A test that pauses a drawing must feed it `withPulseHeld()` and then `withEvents(held = true)`.
  Repeating the last playing frame keeps its events, so the drawing sees a kick on every frame.
- The flash guard has two doors. `limit` answers a light and `allowance` answers a ratio that cannot
  go above 1, and the surface calls `allowance`. The old guard answered a light above the one asked
  for when it held a fall, so a test that read `limit` passed while the surface let the flash
  through. Test the guard through `allowance` (#357).
- An RTSP client lines up its streams only from the RTCP sender reports or the RTP-Info of PLAY;
  until one arrives each stream's timestamps start at zero on their own. The `ffmpeg` command
  line's RTP muxer sends a report only every 5 seconds, so a test relay must hand a joining player
  each stream's latest report at PLAY, as a camera does. Without that, RTSP over UDP played 300 ms
  out of sync, which reads like an engine bug (#395).
- FFmpeg starts an RTSP stream's timestamps again at every PLAY, the one after a pause included,
  from the Range and RTP-Info the reply carries. `RtspCamera` dates each PLAY as a camera does
  (#441).
- FFmpeg pairs RTSP replies with requests in order, not by CSeq. A keepalive reply still unread
  when the PAUSE goes out moves every later pairing by one, and the PLAY after the pause takes a
  keepalive reply with no Range, so the stream starts again from zero. `ResumeShift` in
  `KiteFFmpegSource` moves such a stream back onto its own timeline, and
  `RtspCamera(holdsKeepaliveReplies = true)` makes the crossing happen every time (#996).
- A paused player's keepalives can be half the session timeout plus about a second apart, because
  the engine asks every second and FFmpeg sends only once half the timeout has passed. A test
  camera with a timeout of 2 seconds ends the session now and then. `RtspPauseTest` uses 4 (#997).
- A test of a paused live player needs a pause that outlasts the read-ahead. FFmpeg sends the RTSP
  keepalive from inside a read, and an audio-only stream takes far longer than a short pause to
  fill the default 30 second budget, so the old reads kept the session alive and the test passed
  with the fix taken out. `RtspPauseTest` reads two seconds ahead (#441).
- The `ffmpeg` 6.1 command line's `-sdp_file` holds only the first stream of an RTP output with
  two. It prints a description to standard output as each stream starts, and only the last one
  names both, so a test takes that one (#395).
- The `ffmpeg` command line's RTSP publisher packs about 0.7 s of AAC into each RTP packet, so its
  audio arrives twice a second, up to 0.65 s after the media it carries, and the start of each
  session arrives in one burst, late by as long as the relay took to accept it. Audio arrivals
  therefore measure the packing, not the network. Date the sender's line on the earliest audio
  arrival and measure lateness on the video arrivals after play starts, which come one picture at
  a time within 20 ms (#395).
- The loopback sync readings step by about 30 ms from one run to the next, and now and then within
  a run, and the step is in the engine's clock against the sound actually heard: the test renderer
  is handed each picture within 2 ms of the time that clock gives it. Raw UDP and TCP read 18 ms
  early or 14 ms late, RTSP over UDP 7 ms early or 34 ms late, RTSP over TCP 7 or 38 ms early, and
  the file, steady at 6 ms early, read 28 ms early in three runs of four once the test renderer did
  a little more work per picture. RTSP over TCP's second reading sits on the 40 ms edge of the
  window, so that test can fail on it with no catch-up running at all; the catch-up adds only about
  10 ms of the tempo stage's own spread while it runs (#395).

- A player with a segment store does not send the requests of one without, even in the lifetime
  that fills the store. FFmpeg opens an fMP4 file once for each rendition, and the second open
  already reads what the first one stored. Compare the set of addresses and the count, not the
  request log line by line (#547).
- A segment read to its end from a response in flight hides a store that mixes two files, because
  the response wins over the stored bytes. A test of a changed file reads only a part of the new
  one, closes, and reads the whole in a later open (#547).
- A bare `ffmpeg -ac 2` uses another downmix than the player, so its PCM differs from ours and
  looks like decoder damage. Compare against FFmpeg with the same explicit stereo matrix (#16).

### Language and toolchain

- A C task that runs konan's LLVM tools goes through `CompileKiteRt.ensureToolchain` first. On a
  cold runner a Kotlin/Native compile beside it can still be unpacking the LLVM package, and a C
  task once found `clang` there and no `llvm-ar` (#993). `ensureToolchain` waits for konan's
  `.extracted` list.
- CI test runs on a simulator link every test binary first, one at a time. A link beside a running
  simulator starved it on the small CI Mac, and a test ran out of its one-minute limit (#991).
- Kotlin/Native refuses a comma in a backtick test name, and the JVM accepts it. A name that passed
  every JVM run failed the compile of every native test job (#995). Keep commas out of test names.
- `scripts/test-runs.txt` holds every test run of CI: module, platform and filter. A new test folder
  gets a line there, not in `ci.yml` (#1231). Run `python3 scripts/check-test-coverage.py` after any
  change to it; the check fails when a test folder has no line or a set has no step.
- A property named `field` is unreachable by that name inside any accessor of the same class,
  because `field` is the backing-field keyword there. The compiler then reports "Property must be
  initialized" on a completely different property.
- A member function named like a POSIX call hides the call inside its class on Kotlin/Native. A
  `rename` that called `rename(from, to)` called itself, and the compiler said that `!=` cannot
  compare `Unit` with `Int`. Write `platform.posix.rename` in full there.
- `size_t`, `NSUInteger` and a C `long` have 32 bits on watchosArm64 and androidNativeArm32, so a
  `toULong()` or a `0uL` passed to `fread` fails to compile there only. Pass a size through
  `convert()`, and compare the result after `toLong()`.
- The atomicfu library is a plain dependency. The Kotlin Toolchain applies no atomicfu bytecode
  transform, so each atomic stays a real atomicfu object at run time.
- The API site comes from the Dokka 2.3.1 command line, which `build-plugins/dokka` runs for
  each module. `./kotlin do dokka` writes the pages of each module, and `./kotlin do dokkaSite`
  merges them into `build/dokka/html`. The plugin documents the common `src/` folder of a module. A
  platform folder is on the site only when the module lists it under `dokka.platformSourceDirs`.
- The Dokka plugin has a classpath for the JVM only. An unresolved KDoc link in an Android, Apple or web
  folder therefore shows as plain text and does not fail the run, and one in common or JVM code does
  (#1115). `scripts/check-api-pages.py` compares the pages with the API dumps after `dokkaSite`.
- From Kotlin 2.4.20, ABI validation also writes an Android dump for each module, under
  `api/android/`, so the Android public API is guarded too. A Kotlin bump can add lines to every
  dump at once: 2.4.20 adds a no-argument JVM constructor to each class whose parameters all have
  defaults. Run `./kotlin do updateAbi`, `./kotlin do updateKlibAbi`, `./kotlin do updateKlibOnlyAbi` and
  `./kotlin do updateAndroidAbi`, and read the diff before you commit it.

- An Objective-C category member is not on the Kotlin class: it is a package-level extension and
  needs its own import. `AVSampleBufferDisplayLayer.enqueueSampleBuffer`, its `status` and `error`,
  and `AVPictureInPictureControllerContentSource.create` all read as unresolved until imported by
  name, which looks like the binding missing the API rather than an import missing.
- A Kotlin class that extends an Objective-C type cannot hold constants in its companion: that
  companion maps onto the Objective-C metaclass, which has no storage for them. The compiler says
  "Fields are not supported for Companion of subclass of ObjC type". Put them at file scope.
- On Kotlin/Native, a lambda in a property initializer that names a `val` of the primary constructor holds
  `this`, not the constructor parameter. In a UIKit view whose button keeps that lambda, this is a
  circle that is never freed, and every closed set of controls stayed in memory. Give the lambda the
  value as an argument instead (#1370).
- Apple notification names and userInfo keys arrive as `String?`, not `String`. Keep the
  nullability rather than asserting it away; the interop calls that take them accept null too.
- ExplicitBackingFields only buys something when the field's TYPE differs from the property's, as
  with a `MutableList` behind a `List`. For a Boolean or a Float there is no such pair, and a
  private var with a `get()` is the honest form.
- Trigonometry inside a runtime shader's fold steps costs two to four times the frame on a phone.
  Pass cosine and sine pairs and unit normals from the host instead (#147).
- A depth pass that reads its step budget from `uFinish.w` renders black when that uniform is
  unset, which reads like a broken field rather than a missing budget (#147).
- Compose has no slider role, so `Role.Slider` does not compile. A custom slider gets
  `progressBarRangeInfo` and a `setProgress` action instead (#326).

### Engine invariants, each of which caused a real bug when violated

- **The actor releases a session only through `releaseWithinDeadline`.** A `releaseSession` call on
  the actor lets one native close that never returns stop the player and every later close. A stop
  did that (#590), then both gapless joins (#992).
- **A write of `SCHEDULER_RUNNING` to a parked schedule sends `schedulerNudge` with it.** The
  parked schedule polls every 50 ms, and `SyncLaw` corrects no offset under 40 ms. Without the
  nudge the picture started up to 50 ms after the sound and kept up to 40 ms of it (#995).
  `VideoPlayback.tick` aligns once per start, and only to a `settled` audio clock reading.
- **The audio submit call bypasses the whole pipeline. The decoded-submit call is the real door.**
  Submit writes its floats straight to the ring: no channel mix, no resample, no tempo. A caller who
  reaches for it because the format already matches gets audio that skipped every stage. The first
  version of the volume latency test used it, set a volume, and measured nothing at all.
- **Volume and mute belong to the ring, not to the pipeline.** A gain applied as samples are
  written cannot reach audio that is already buffered, so a change stays inaudible for the ring's
  whole depth: at least 200 ms, and twice the AudioTrack buffer on Android (240 ms on the ASUS; it
  was 960 ms before #375). Measured at 174 ms of lag on a 171 ms ring. Moving the gain back into the
  pipeline would be a regression that looks like a simplification. The same holds one stage further
  on Android: the AudioTrack's own 120 ms buffer plays a ring gain late too, and the ASUS heard
  about 170 ms. So a sink that answers `setDeviceGain` takes the volume up to unity after its
  buffer, and the ring keeps only a boost (#14).
- **Three things stop a paused player aging: the freeze at pause, the re-anchor at resume, and
  the anchor floor at resume.** The ring keeps its last anchor through a pause. Applied after play,
  that anchor counts the whole pause as played time: on real macOS output a two second pause read
  two seconds ahead for about 30 ms after play (#153). So `AudioPlayback` ignores every anchor that
  is not newer than the one the ring held at play, and the re-anchored frozen clock carries the
  position until the device reports again. Neuter the freeze and a one-minute pause moves the
  position from 1.3 seconds to one minute 1.3. The ring's anchor is the authority while the device
  runs, and the frozen clock is the authority when it does not. Do not simplify any of the three on
  the reasoning that another covers it.
- **A speed change never seeks, and the ring never carries a speed.** `AudioPlayback` writes one
  timestamp into the ring per epoch and dates the rest by counting frames. Each speed change, each
  gap in the decoder's timestamps and each gapless join is a line in its playout timeline, placed at
  the output frame where the tempo stage reaches it. Flushing on a speed change brings back the 60
  to 110 ms silence and the Buffering blink that a half-percent sync nudge caused (#373).
- The tempo stage reports the ideal line the speed asks for, not where each block came from. Blocks
  lead or lag that line by up to 20 ms, and by about 60 ms at most while a splice waits for an attack
  to pass. Dating the clock from block positions would make it jump at every splice (#373).
- A parked video lane is not a selected queue. Its packets are thrown away as they arrive, so its
  queue is always empty; counted, it made the open wait 10 s for a picture and the interleaving
  relief cut the audio until the end of the file (#374).
- A selected stream that gives no packet while the read-ahead budget is full is over for now, as
  in mpv: its queue ends, its lane drains, and the first packet that comes back reopens the queue.
  The sound then returns through the in-place change, and the picture through a flush and the next
  keyframe. Cutting the fullest queue instead lost 15 s of sound in a file whose picture ended
  early. A stream fed within the last 10 s of reads is read past the budget, or a returned picture
  ends again at every empty moment (#570).
- The scripted decoders refuse a packet after the drain signal until a flush, as libavcodec does.
  Before, a test passed with a drained decoder fed again, which FFmpeg answers with an error (#570).
- A sink that reports `FormatChangeRequested` only sets a flag; the actor reopens the output in
  `handleOutputChange`. The reopen parks the two sound lanes, keeps the decoder and the queue, and
  pads silence from the commit point, so the position does not jump. Flushing there would bring
  back the Buffering blink, and reopening from the sink's own lane mutates the session off the
  actor (#563).
- All session mutation happens on the actor, in a command execution or a pass handler. Never mutate
  session fields from another coroutine.
- A decoder belongs to its worker's dispatcher. Park the worker, mutate, release. A refusal to park
  means fall back, never force.
- Never wait on a drawing thread's dispatcher from Android's main thread. A channel's `receive`
  returns without suspending when a signal is already waiting, so a worker that is behind never
  gives its thread back, and a task queued behind it waits for as long as frames keep coming. The
  Android surface renderer did that in `surfaceChanged` and froze an app past the 5 second limit.
  The fence for a destroyed Surface is a lock held only from canvas lock to post, with a time limit.
- Epochs: an in-place track swap does not bump the epoch, because video work must stay valid. A
  fresh queue is flushed to the current epoch or the demux worker's offers are rejected. A fresh
  component is aligned to the epoch the world is already at. Missing one of those resets is why
  every open after the first once sat dead for ten seconds.
- Any path that retires subtitle state must withdraw the drawn overlay itself, by publishing an
  empty overlay with a bumped generation. The renderer is shared across sessions and the "did I
  publish" key is per session, so the last text otherwise stays on screen forever.
- Every command reply completes exactly once, as applied, discarded or superseded. A track
  selection can sit held while a seek runs and execute a pass later; never assume same-pass
  execution.
- Frames and packets are closeable, closed exactly once, on the worker that owns them. The ring is
  freed only after the feeder is joined, and a flush needs both ring sides quiescent. A leaked
  1080p frame is 3.11 MB; a 4K one is 24.9 MB.
- The cue alpha contract is premultiplied end to end. Both platform rasterizers produce it
  naturally and consumers upload it unconverted. Premultiplying twice renders white text grey.
  The one straight colour is `CoverageMask.color`, the colour of a typeset image that crosses as
  coverage: a renderer that tints premultiplies it itself (#1378).
- The packet queue's trim-before call trims by a packet's end and stops at a packet with no
  timestamps, with callers passing an assumed duration for that case. That single behaviour is the
  whole reason a long cue survives a track switch. Do not optimise it away.
- Interleaving relief runs only while some selected queue is held under readiness by the budget,
  and it cuts the fattest inactive lane first. Cutting on any over-budget state eats the switch
  caches of every healthy paused session, which broke five tests the first time.
- The downmix normalize policy is off by default, matching FFmpeg and other players: merged
  surrounds sum without normalising unless a caller asks. Tested both ways. Do not flip the
  default.
- The CoreAudio callback's timestamp ends at the device, not at the ear. The Apple sink reads the
  rest from the system (device plus stream latency on macOS, the session's output latency on iOS)
  and the C sink adds it to every anchor. The buffer and the safety offset are already in the
  timestamp, so adding them, as mpv does, counts them twice. A MacBook Air's own speakers report
  28 ms, so the figure is not only for Bluetooth (#495).
- A paused clock takes a device anchor only as it stands now, its time less what is still to
  play before it, and only when that moves the clock back, so an anchor dated a buffer ahead
  cannot push a frozen clock past the sound heard (#646), and resume re-arms a timestamp floor so
  a pre-pause device timestamp can never anchor the clock afterwards.
- The C real-time island stays C. The device callback has no allocator, lock, log or framework
  call, proven by disassembly through the render check script, and nothing managed ever runs on the
  device thread. The Kotlin ring is the C ring's differential oracle; never delete the portable
  implementation.
- The JVM and native `BlockingMediaIo` reader's use of a blocking call is safe only because close
  never queues behind the demux lane. That reasoning is load bearing; re-check it before touching
  either side. The web reader refuses instead of blocking.
- libass' change detection compares against the last frame it drew for a track WITH events. A
  track flushed to no events skips that bookkeeping, so the first render after events come back
  reports "unchanged" against the picture from before the flush. The C driver tracks what it last
  emitted itself; do not trust the verdict alone.
- The typesetter's "unchanged" answer is null, and null means "what it was". A caller that treats
  null as "nothing" draws blank frames; the engine's lane and the corpus test both carry the last
  picture forward.
- Every typesetter call happens on the raster lane, including close, and requests coalesce: the
  actor posts the newest and a CAS on the lane's running flag decides who renders it. Bypassing
  that to call libass from the actor is a data race with the render in flight.
- Overlay pixels cross into the web renderer as one Latin-1 string per image, never one byte per
  JavaScript call. The per-byte form cost more than the video once typesetting redrew every frame.
  A picture that libass typesets on the web does not cross at all: its coverage stays in a JavaScript
  array, and reading `RgbaBitmap.pixels` copies it into Kotlin once (#898).
- A held frame, which is a paused player, keeps its levels and its pulses. Anything in a drawing
  that runs on wall time or draws random motion must multiply by `frame.audible` or check
  `frame.held`, or the picture moves under a pause. The trail feedback, the camera shake and the
  cycle clocks each did that (#321). `PausedPictureTest` renders every drawing through a pause.
- Every drawing multiplies its light by `VizRenderState.lightScale`, because the flash guard cannot
  dim a finished frame. Bars and Alchemy did not, and the guard could not touch them (#313).
  `FlashGuardReachTest` renders every drawing at half the allowed light.
- The Skia triangle call needs arrays as long as the corners they hold. `TriangleMesh` therefore
  draws from copies padded to a power of two, one array per size. The extra corners sit on corner
  zero and the extra triangles are `0, 0, 0`, so they draw nothing. Exact copies allocated 598 KiB
  a frame in Fracture, because it flushes several batches of different sizes (#331).
- Each reader of `AudioVizState` takes its frames through its own `frameSource()`. The event cursor
  hands an event to its caller once, so a surface capped below the display rate would lose the
  events of the display frames it skips if it read `state.frame` (#312).
- Compare `VizRenderState.instant`, a Double, to tell one display step from the next, never
  `timeSeconds`. A Float clock stops adding a frame to itself after about 36 hours at 144 Hz, and
  every drawing then stands still (#349).
- `Spring` and `Envelope` carry the Euler step that the drawings were tuned with at 60 Hz over to any
  step length, as a power of its 2 by 2 map. The textbook solution of a spring would raise every
  punch by about a quarter at 60 Hz, so do not swap it in as a simplification (#361).
- The spectrum histories take 60 rows for each heard second, not one row for each display step. A
  row per step shortens the span on a fast screen and keeps writing under a pause (#355).
- KiteFFmpeg changes what FFmpeg's HLS demuxer does alone. A seek reads from the start of the segment that
  holds the target and lands on the last keyframe at or before it, where stock FFmpeg gives the first
  one of the segment. The times go on over `EXT-X-DISCONTINUITY`: each part moves to its place in the
  playlist, except one whose clock already runs on within 50 ms (#1897). The demuxer reads a run of
  byte-range fragments of one file through one reader, so playing from the start asks for that file
  from byte 0 only, and a range request appears only after a seek (#209).
- FFmpeg reads the playlist of an HLS stream that has ended once and never again, so a line
  written into it later is never seen. A variant change in place therefore serves each segment at
  an address of the player's own, and decides which variant's bytes it gives when FFmpeg asks for
  them (#464).
- FFmpeg's MP4 reader marks a sample of a fragment to be dropped after decoding when its decode
  time does not pass the last one of the fragment before, as an overlap of two fragments. A
  stream with B-frames decodes ahead of what it shows, so its first fragment after a join with a
  stream that has none lost two pictures, with every packet still arriving. `Fmp4Rewrite.Plan.joined`
  holds decode times at the segment's first shown time. MPEG-TS has no such rule (#464).
- FFmpeg's MP4 reader takes the first initialization's edit list offset from every time of a
  fragment, whatever initialization the fragment was made for. Two variants of one ladder differ
  there when only one has B-frames, by two frames in the fixture, so `Fmp4Rewrite` moves each
  time by the difference (#464).
- FFmpeg's MP4 reader keeps the first `moov` it sees and skips every later one, and a decoder keeps
  the last H.264 or HEVC parameter sets it was given. So every fMP4 segment of a joined DASH
  presentation carries its own Period's parameter sets in band, even a Period whose
  initialization is the stream's own: without them a third Period decoded with the second's
  picture size (#403).
- The playlist of a DASH track that joins Periods names one initialization for fMP4 or WebM, that of
  the first Period listed, and the reader writes every segment for it. The variant switch then
  writes the segment again for the first variant's initialization, in that order. A playlist that
  names each Period's own initialization is one the switch does not serve, so every quality change
  opens the stream again (#566).
- Each live protocol in FFmpeg takes its read timeout under its own name, and without one it
  waits for a silent sender for ever: http, tcp and rtmp take `rw_timeout`, udp takes its own
  `timeout`, and rtsp takes the demuxer's `timeout`. The rtp reader waits for its first packet
  through a protocol it opens from the address alone, so no option reaches it and the timeout goes
  in the address as `?timeout=`, in microseconds. Over a TCP connection a silent sender takes two
  timeouts to fail a read once playing, because FFmpeg waits again after the first; the command
  line does the same (#395).
- FFmpeg lets an input opened through `file` reach only `file`, `crypto` and `data`, so an SDP file
  on disk opens and then fails to reach the RTP session it describes, until the open names `udp`
  and `rtp` in `protocol_whitelist` (#395).

### The web target

- Kotlin/Wasm has no bulk typed-array bridge: naive per-byte crossings run at roughly 96,000 calls
  per second of audio and killed the first web input path. Cross per chunk, with the tight loop
  living in JavaScript.
- The latin1 pack trick corrupts bytes over 0x7F if anything encodes the string as UTF-8 in
  transit. The 0 to 255 ramp test exists for exactly that and must never be weakened to ASCII.
- Building a raster image from a Kotlin byte array costs 107 to 153 ms per 1080p frame, which is 55
  to 85 MB per second across the managed heap boundary. The web renderer therefore keeps pixels in
  the codec module and draws through the canvas image call, at 2.5 to 2.9 ms. Never route web video
  pixels through the Kotlin heap.
- A per-pixel conversion loop on the web is about 5 times slower than the same loop in JavaScript
  and about 10 times slower than the media library's own scaler inside the module. Convert in C,
  beside the decoder.
- A 64-bit integer across a JavaScript function boundary needs the big-integer build flag and
  arrives as a JavaScript big integer. The convenience call helper has no type spelling for it, so
  call the export directly; a silent truncation there corrupts every timestamp.
- Without cross-origin isolation headers, importing the threaded artifact hangs rather than
  erroring. Feature-detect isolation before the import. The default artifact stays single-threaded
  for exactly this reason.
- Every browser audio context starts suspended until a user gesture: the queue fills, the feeder
  backs off, and the audio-mastered clock sits at zero. That is correct behaviour, not a hang, and
  an embedder has to know it.
- A hidden browser tab never fires its frame callback and suspends audio under the autoplay policy,
  so a frame-rate readout from a hidden tab means nothing. Measure per-frame cost spans instead.
- C struct fields are read from JavaScript by byte offset, and those offsets come only from the
  committed generated layout file. A wrong offset reads the neighbouring field and answers
  something plausible.
- The web worker's protocol copies every field of the snapshot, a track, an item and each warning
  by hand, and its decoders fill a missing field from the default, so a new member that skips it
  reads on the page as "nothing" and only a new warning breaks the build. Add each new member both
  ways and set it off its default in `WorkerProtocolTest`; three fields and a warning went missing
  this way at once (#517). Raise `WORKER_PROTOCOL` with any such change: the worker file ships apart
  from the page, and the start refuses a worker whose number differs (#905).
- The worker browser tests read their test server from `scripts/web-tests/probe.mjs`, and
  `scripts/web-tests/browser.mjs` serves all of `testmedia` beside it. A new kind of request that
  a test makes to that server goes into `probe.mjs` (#546).
- The player in a Web Worker has one thread. It reads `http` and `https` through KiteFFmpeg's async
  codec module, so a read that waits for the next live segment suspends and the worker answers on
  (#568). With no async module loaded it falls back to synchronous requests, and then FFmpeg waits
  inside the read: the open of a live DASH stream answered after 26 s that way. Every codec call of
  the async module waits for the module's one lane, so a decode waits while a read is parked there.
- A browser's fetch follows a redirect by itself, and Ktor's response keeps the address it asked
  for. `KtorMediaIo` marks its requests, and a wrapper of the global fetch adds the address that
  answered as `x-kite-landed`. Without it, a manifest behind a redirect resolved its segments
  against the old address.
- `runBlocking` does not exist on the web target because there is no thread to block, so a shared
  test written with it will not compile there. The fix is the test-coroutine builder, not moving the
  test into a narrower source set: narrowing silently removes it from every target that no longer
  sees it. Moving two files out of the common test set here would have dropped 32 tests from the
  Android host run with nothing going red to say so. Count tests per target before and after any
  source-set move.
- Kotlin/JS builds every `Regex` in JavaScript's unicode mode, which refuses a `]` or `}` that
  closes nothing, so a pattern the JVM, native and Wasm all accept throws on JS, and inside an
  object it takes the whole object down. Escape them. A `Float` there is a 64-bit number, so a value
  read back from a `FloatArray` misses its literal by the float's rounding and 1.0f prints as "1";
  compare floats within a tolerance and never by their text. The Wasm run proves nothing about any
  of this, which is why the JS half has its own CI job (#537).

### Platform truths, measured on real hardware

- Android's filter quality setting above none collapses to one boolean flag, so the drawing step
  cannot resample better than bilinear no matter what it is asked. Scaling quality on Android can
  only live in the GL blit. Device proven.
- On a low-end phone chip, per 1080p draw over a 6.83 ms plain blit: dither costs 1.30 ms,
  debanding costs 7.72 ms, and a better scaling kernel costs 22.01 ms. Dither is affordable on floor
  hardware; the kernel is not a default there.
- Render passes have a characteristic failure: a pass that compiles, costs every tap, and does
  nothing. Three of four findings in that area were exactly that. A test that only asks whether the
  code ran cannot catch it; golden-image deltas can.
- An Apple display reports its current HDR headroom as 1.0 until some layer asks for extended range,
  and only then rises, to 2.0 on a MacBook Air M2 and 8.0 on an iPhone 16. Decide on extended range
  with the potential headroom and tone map to the current one, or nothing ever switches (#68). Another
  process can read the current value while a clip plays, which is the cheapest proof that it did.
- A developer Mac with an older Apple chip has no AV1 silicon, so it can only ever prove the AV1
  hardware refusal path. Positive proof needs newer silicon.
- Feel-testing on iPhone is release-build only: a debug shared framework collapses the software
  frame path by roughly 30 times and invalidates any judgment about responsiveness.
- The proven device-debug workflow is to reproduce the device bug in the virtual-time harness on
  the JVM first. Every real device bug of the past sessions reproduced there before it was fixed.
  The exposing fixture class is a long-GOP animation file with a dense subtitle track of roughly
  70,000 cues; short clean files hide these bugs.
- The player's own counters cannot see judder, so measure Android video cadence with
  `adb shell dumpsys SurfaceFlinger --latency '<layer>'`, whose rows hold each frame's requested and
  real on-screen time for the last 127 frames (#137). Two traps in using it: `dumpsys SurfaceFlinger
  --list` prints each name wrapped in `RequestedLayerState{...}`, so a bare-name grep finds
  nothing, and the layer id changes when the surface is recreated, so re-read it for every sample.
- `dumpsys gfxinfo` and the compositor disagree on purpose, and only the compositor answers the
  question a viewer asks. On one visualiser run gfxinfo reported 21 to 41 percent janky frames
  while the compositor showed not one dropped frame over four samples. gfxinfo counts a frame's
  whole duration against a deadline, and the render pipeline is two to three frames deep, so a
  14 ms frame still presents on every 8.33 ms refresh. A gfxinfo window also covers surface
  recreations and screen transitions, which a per-layer latency sample does not.
- A debug install is `run-from-apk`, with no ahead-of-time code, so a hot Kotlin loop starts
  interpreted and stays slow until the just-in-time compiler catches up. It made the visualiser's
  song scan three times slower than the same code in a release build. Debug-build timing is not
  release-build timing; check `dumpsys package <pkg> | grep -A3 'Dexopt state'` before believing a
  measurement, and force the comparison with `cmd package compile -m speed -f <pkg>`.
- `/proc/<pid>/fd` belongs to the application's own user, so `ls` from `adb shell` is denied and
  `grep -c` on the denial counts zero, which reads exactly like "nothing is open". Use
  `run-as <pkg>`, which needs a debuggable build; on a release install, measure the application's
  processor time from `/proc/<pid>/stat` instead, which anyone may read.
- Android's `date` has no `%N`, so nanosecond timing in a device shell loop silently produces
  garbage and the arithmetic overflows into negative numbers. Use `date +%s` and second resolution.
- A processor-time reading means nothing without the screen state: on a dozing screen the
  visualiser stops drawing and the application's use falls to about half a core from audio alone.
  Check `dumpsys power | grep mWakefulness` first, and hold the screen awake with
  `adb shell input keyevent 0` during a long measurement (#138).
- One Matroska timestamp gap misstates a frame rate by up to 2 percent, because Matroska rounds to
  whole milliseconds, and a phone asked for 24.39 fps instead of 23.976 picked a 48 Hz mode that
  put a third of the frames on the wrong refresh (#137).
- Since Android 14 MediaCodec promises a rendered callback for every shown frame, but on an ASUS ROG
  Phone 9 it also reported frames that SurfaceFlinger never showed, so the lost-frame count catches
  only part of the losses (#139).
- The sample app holds no keep-screen-on and its Compose screens are not exported, so a device
  measurement longer than five minutes needs `adb shell input keyevent 0` now and then, and the
  Compose screen opens from the launcher's button (#138).

## Decisions already made

Do not reopen these without new evidence.

- FFmpeg is the one media truth. No platform demuxers or decoders as a source of truth; hardware
  acceleration only as decoders and acceleration paths inside it, with software fallback.
- No new mandatory native libraries. Kotlin, or shader source we author, first. A native library
  only as an optional module when no Kotlin path can exist, or when correctness parity demands it.
  Verdicts already given: an XML library never, because manifests parse in Kotlin; a TLS library
  and an HTTP library rejected, because vendored crypto is a recurring security duty and TLS comes
  from the operating system through the HTTP client's engines; a GPU video processing library
  rejected as a dependency, because its viewer-visible value is roughly 150 lines of shader we can
  author, its correctness core already ships, and it cannot follow the engine to the web.
- Native Linux and Windows have no https and no output backend, and both are decisions rather than
  gaps. Those targets have no operating-system TLS to delegate to, and writing native sinks for
  them would duplicate what the JVM already does: desktop rides the JVM, which has an audio device,
  a video view, https, and the whole conformance matrix passing. The targets stay declared and
  empty so the real-media tests resolve on Linux and so a native consumer has the common types to
  implement the output SPI against.
- Every Android ABI the media library builds stays supported, which is `arm64-v8a`, `armeabi-v7a`
  and `x86_64`, and the minimum SDK stays where it is. `x86` has no cross-build in the sibling, so
  no artifact ships it, and `KitePlayer()` throws in an `x86` process. "The minimum SDK excludes
  32-bit" is true for phones and false for television: the common streaming sticks are 32-bit only
  and budget boxes ship a 32-bit userspace.
- Both Compose video paths are permanent by design. The interop platform view is the sustained
  playback default, because the system compositor presents and the GPU idles. The Compose-native
  primitive is what allows clipping, alpha and shared-element transitions. Neither replaces the
  other, and the trade is stated in KDoc rather than fought: platform-view video takes no clip,
  alpha or shader.
- Subtitle overlays composite in output space on every renderer, not in fitted-video space.
- The Core Graphics renderer is the permanent correctness reference. Metal is the qualifying
  renderer.
- The browser's own media source extension with a video element was rejected for the web: it cannot
  serve the format matrix and it surrenders frame-level control. The plan is a hybrid, where
  demuxing stays in the media library compiled to the web and decoding goes to the browser's codec
  API where allowed, with the library as the fallback, chosen per stream behind the decoder
  interface.
- The default web artifact is single-threaded, with no vector instructions and no cross-origin
  isolation, because a player that hangs on an embedder's site is worse than one three times
  slower.
- 4K is a hardware question, permanently. Software 4K is a non-goal by decision, and the 4K verdict
  is an exit criterion of the hardware decode work, decided on a measured clip.
- Digital rights management is out of scope until a product decision, and reports a typed
  unsupported error. Casting is a remote-target abstraction for a later horizon. Optical disc menus
  are out entirely.
- The animation upscaler ships as a curated built-in port with two quality tiers. Compatibility
  with that upscaler's wider ecosystem of user shaders is explicitly out of scope.
- A descriptor-backed source gets positional reads, not documentation and not an engine-side
  duplicate. A duplicate shares the file offset, which is the bug itself.
- A composite build was declined. The twin repositories resolve through published pins, or
  through an explicit opt-in to the local Maven repository.
- Artifact checksum verification is off. The Kotlin Toolchain has no lock file or verification file
  for Maven downloads. A dependency hygiene script guards what can be guarded instead.

## Facts about the pair of repositories

- One product, two repositories. The media library is `../KiteFFmpeg`. Each has its own issue
  tracker and neither has a private planning file.
- The media library's artifact was renamed, and its version went backwards on purpose: a new
  artifact id is a new artifact to the public repository, so the line restarted with the name. The
  new number is strictly newer than the old line's. Never "fix" it by bumping past the old line.
- The reader primitive in the media library that reselects streams has a caller here:
  `KiteFFmpegSource.selectStreams` calls `reselect` to add a stream that a packet announces (#509)
  and to change teletext pages (#510). The engine's own interface has no reselect member.
- The consumer application pins this project in its own version catalog, adapts it in one file, and
  offers it on a home-screen selector; another engine is its default on Android.
- Pulling logs off an iPhone for that application uses the device control command with the
  application data container domain, and an in-room setting adds one statistics line per tick.
- The goal for both libraries is every Kotlin Multiplatform target, a simple Kotlin API that apps
  outside Kotlin Multiplatform can also use, broad rendering options, strong debugging, and high
  performance and fidelity for video, audio, subtitles, chapters and metadata. KitePlayer aims to
  match or beat mpv and VLC wherever they apply. This is the goal, not a claim of current support
  or of measured parity.

## The 0.0.23 module boundary

The agreed entry-point and automatic-transport contract is in `docs/module-contract.md`.
`kiteplayer` owns default construction. The complete Compose
entry point is `kiteplayer-compose`; `kiteplayer-compose-ui` only supplies presentation.
FFmpeg/native view adapters live in `kiteplayer-view-bindings`, below both construction and
Compose. Their existing package names stay compatible.

Network provider discovery lives below direct core creation. Explicit item IO and configured
resolvers win, including a configured resolver that returns null. `NetworkConfig.autoResolve`
turns automatic discovery off. The automatic provider uses reader-owned clients; merely creating
a player allocates no HTTP client. Native/web eager registration is toolchain-sensitive, so test
optimized consumers that reference no network symbol.

`kiteplayer-adaptive` holds the DASH reader, the reader of TTML subtitles in HLS and the reader of
HLS playlists (#1006), with no HTTP client (#546). Its packages are still `network.dash`, `network.xml` and `network`, so the public
names did not move. `kiteplayer-network` gives it Ktor's requests and keeps the `Dash` object. The
player in a Web Worker gives it synchronous requests, and names the module itself on wasmJs. What
the two transports call is behind `KitePlayerInternalApi`: `DashDoor`, `DashTransport`, `HlsTtml`.
Keep Ktor out of this module. The worker binary links `kiteplayer-network` and Ktor, and reads
`http` and `https` through them since #568 (`WorkerAsyncResolver`); a `blob` address still takes
the synchronous reader.

`kiteplayer-analysis` holds the sound analysis of the visualiser with no Compose (#1325). Its package is
still `audioviz`, so the public names did not move. Its published values have internal constructors, and
the tests of `kiteplayer-audioviz` make them through `audioviz.readings`. Add a new value there too.

`kiteplayer-libass` rides `kiteplayer` the same way and is discovered the same way, through
`SubtitleTypesetterProvider`. The engine typesets only the primary ASS/SSA track, on the raster
lane, at video frame cadence, and publishes only when libass reports a change. On the web the
engine is a separate `kiteass.mjs` module the page hosts (a GitHub release asset, the libass `web`
zip, because a toolchain publication carries no extra files and a browser distribution does not
inherit library resources); the first ASS track loads it from `./kiteass.mjs`, which resolves
beside the importing Kotlin module rather than the page, and the typesetter stays pending, keeping
current state rather than a log of calls, until it lands. A load that fails or takes more than ten seconds, or more than 64 MB of
waiting data, hands the track to the built-in styling.

## The libass chain

- The chain (libass, HarfBuzz, FreeType, FriBidi) is cross-built in the sibling and found in this
  order: `KITEPLAYER_LIBASS_ROOT`, then `../KiteFFmpeg/native-libs/deps`, then a download from the
  KiteFFmpeg release pinned in `kiteplayer-libass/ass-chain.sha256`. CI and a fresh clone take the
  third road, so the release asset must exist before either can build the module. Package the
  assets with the sibling's `scripts/package-ass-chain.sh` and re-pin after every chain rebuild.
- The four archives are merged into one `libkiteass.a` per target before cinterop embeds it. Four
  archives embedded separately depend on the consumer's link order; one archive does not.
- The desktop JVM adapter is linked from the same chain, so the Linux and Windows chains must be
  built with `-fPIC`. libass builds through autotools, which adds none; the sibling's chain task
  now passes it, and a chain built before that refuses to enter a shared object with "relocation
  cannot be used against symbol 'font_constructors'". Rebuild the chain, do not patch the link.
- Cross-linking a Linux shared object with konan's clang needs the gcc runtime directory passed
  with `-B` as well as `-L`, or lld cannot find `crtbeginS.o`.
- The publish path must set `KITEPLAYER_LIBASS_REQUIRE_ALL_HOST_JNI=true`, which turns a desktop
  adapter this machine cannot link, or a web module this machine cannot link (no `emcc`), into a
  failure, and `KITEPLAYER_LIBASS_REQUIRE_ANDROID_JNI=true`, which does the same for an Android
  adapter with no NDK. Without them the artifact quietly ships without that half and the player
  there warns `TypesetterUnavailable` and keeps the Kotlin tier. `scripts/check-libass-jars.sh`
  opens both jars after a publish (#776).
- The wasm32 chain is built by the sibling's `buildAssChainForWasm32` with emscripten. HarfBuzz
  promotes warnings to errors through pragmas in `hb.hh`, which no `-Wno-` flag and no
  `-Dwerror=false` can undo; `-DHB_NO_PRAGMA_GCC_DIAGNOSTIC_ERROR` is its own switch for that, and
  emscripten's newer clang needs it. Times cross the module boundary as doubles, never 64-bit
  integers, so the big-integer flag is not needed; keep it that way.
