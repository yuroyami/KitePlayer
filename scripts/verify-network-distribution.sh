#!/usr/bin/env bash
# Stage exact checkout publications, then prove automatic transport from an isolated consumer.
# The endpoint must serve nonempty bytes. iOS starts only the explicitly selected simulator.
# The consumer is a Gradle build (verification/network-consumer), so it proves what Gradle users get.
set -euo pipefail

probe_root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
probe_consumer="$probe_root/verification/network-consumer"
probe_repository="$probe_root/build/verification-maven"
probe_gradlew="$probe_root/verification/gradlew"
probe_version="$(sed -n 's/^    version:[[:space:]]*//p' "$probe_root/library.module-template.yaml" | tr -d '\r')"
probe_stage=false
probe_run=false
probe_target=all
probe_url=http://127.0.0.1:8765/media
probe_simulator=
probe_node=node
probe_android_serial=
probe_refresh=true
probe_serve=false
probe_build_only=false
probe_optimize=true
probe_adb=adb
probe_sdk="$(sed -n 's/^sdk.dir=//p' "$probe_root/local.properties" 2>/dev/null || true)"
if [[ -x "$probe_sdk/platform-tools/adb" ]]; then probe_adb="$probe_sdk/platform-tools/adb"; fi

usage() {
    cat <<'USAGE'
Usage: scripts/verify-network-distribution.sh --stage
       scripts/verify-network-distribution.sh --run [--target jvm|macos|ios|wasm|android|all]
              [--url URL] [--simulator UDID] [--node PATH] [--android-serial SERIAL] [--adb PATH]
              [--reuse-staged-cache] [--serve] [--build-only] [--dont-optimize]

--stage and --run may be combined. Runs both without-network and with-network consumers.
The default URL is http://127.0.0.1:8765/media and must serve nonempty bytes.
--serve starts a server of its own on this machine for the run and uses it instead of --url.
The iOS probe requires an explicit simulator UDID and waits for that device to boot.
The Wasm probe requires a Node version supporting Kotlin's current Wasm output.
Android requires --android-serial; "all" includes Android only when that flag is supplied.
Use --url http://10.0.2.2:8765/media for an emulator to reach a server on the host.
The Android app is a non-debuggable release shrunk by R8 and signed for local installation.
--build-only builds that app and checks what R8 kept of the network reader. It needs no device.
--dont-optimize builds it with -dontoptimize, so R8 does not write the service lookup out of the code.
--reuse-staged-cache skips dependency refresh only for repeat runs against unchanged staged bytes.
USAGE
}

while [[ $# -gt 0 ]]; do
    case "$1" in
        --stage) probe_stage=true; shift ;;
        --run) probe_run=true; shift ;;
        --reuse-staged-cache) probe_refresh=false; shift ;;
        --serve) probe_serve=true; shift ;;
        --build-only) probe_build_only=true; shift ;;
        --dont-optimize) probe_optimize=false; shift ;;
        --target|--url|--simulator|--node|--android-serial|--adb)
            [[ $# -ge 2 ]] || { usage >&2; exit 2; }
            case "$1" in
                --target) probe_target="$2" ;;
                --url) probe_url="$2" ;;
                --simulator) probe_simulator="$2" ;;
                --node) probe_node="$2" ;;
                --android-serial) probe_android_serial="$2" ;;
                --adb) probe_adb="$2" ;;
            esac
            shift 2 ;;
        --help|-h) usage; exit 0 ;;
        *) usage >&2; exit 2 ;;
    esac
done
[[ "$probe_stage" == true || "$probe_run" == true ]] || { usage >&2; exit 2; }
if [[ "$probe_stage" == true && "$probe_refresh" == false ]]; then
    echo 'Do not reuse dependency caches while staging new bytes.' >&2; exit 2
fi
[[ -n "$probe_version" && "$probe_version" != *$'\n'* ]] || { echo 'Expected one publishing version in library.module-template.yaml' >&2; exit 2; }
case "$probe_target" in jvm|macos|ios|wasm|android|all) ;; *) usage >&2; exit 2 ;; esac

selected() { [[ "$probe_target" == all || "$probe_target" == "$1" ]]; }
android_selected() {
    [[ "$probe_target" == android || ( "$probe_target" == all && -n "$probe_android_serial" ) ]]
}
if [[ "$probe_run" == true ]]; then
    if selected ios; then
        [[ -n "$probe_simulator" ]] || { echo 'Pass --simulator UDID for the iOS probe' >&2; exit 2; }
        command -v xcrun >/dev/null
    fi
    if selected wasm; then command -v "$probe_node" >/dev/null; fi
    if android_selected; then
        [[ -n "$probe_android_serial" || "$probe_build_only" == true ]] || { echo 'Pass --android-serial SERIAL or --build-only for Android' >&2; exit 2; }
        [[ "$probe_build_only" == true ]] || command -v "$probe_adb" >/dev/null
    fi
fi

if [[ "$probe_stage" == true ]]; then
    # kiteplayer-network reads DASH through kiteplayer-adaptive, which reads XML through
    # kiteplayer-subtitles, so its metadata names both modules.
    "$probe_root/scripts/stage-verification-maven.sh" \
        kiteplayer-core kiteplayer-network kiteplayer-adaptive kiteplayer-subtitles kiteplayer-rt
fi
[[ "$probe_run" == true ]] || exit 0
[[ -d "$probe_repository" ]] || { echo 'Run --stage before --run' >&2; exit 2; }

# Check the success marker as well as process status: an async entry that exits before its probe
# finishes is not proof. pipefail preserves failures even though output is also saved in the log.
run_probe() {
    local probe_log="$1"
    shift
    "$@" 2>&1 | tee "$probe_log"
    grep -q "^NETWORK_PROBE_OK expectedIo=$probe_enabled observedIo=$probe_enabled bytes=" "$probe_log"
}

if [[ "$probe_serve" == true ]]; then
    # A free port, and one page that answers every address with bytes. It stops with this script.
    probe_served="$(mktemp -d)"
    python3 -I - "$probe_served/port" <<'PY' &
import http.server, os, sys


class Page(http.server.BaseHTTPRequestHandler):
    def do_GET(self):
        body = b"kiteplayer network check\n" * 64
        self.send_response(200)
        self.send_header("Content-Type", "application/octet-stream")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def log_message(self, *args):
        pass


server = http.server.ThreadingHTTPServer(("127.0.0.1", 0), Page)
with open(sys.argv[1] + ".new", "w") as port:
    port.write(str(server.server_port))
os.rename(sys.argv[1] + ".new", sys.argv[1])
server.serve_forever()
PY
    probe_server=$!
    trap 'kill "$probe_server" 2>/dev/null || true; rm -rf "$probe_served"' EXIT
    for _ in {1..50}; do [[ -s "$probe_served/port" ]] && break; sleep 0.1; done
    [[ -s "$probe_served/port" ]] || { echo 'The local server did not start' >&2; exit 1; }
    probe_url="http://127.0.0.1:$(cat "$probe_served/port")/media"
    echo "Serving $probe_url"
fi

# What R8 must leave of the network reader. ServiceLoader finds it by the names of two classes: the
# interface and the provider. The mapping must not rename either, and the app must hold the provider.
# With -dontoptimize the lookup itself stays, so the app must hold the service file as well.
check_r8() {
    python3 -I - "$1" "$2" "$3" "$4" <<'PY'
import re, sys, zipfile

mapping, apk, network, optimized = sys.argv[1], sys.argv[2], sys.argv[3] == "true", sys.argv[4] == "true"
interface = "io.github.yuroyami.kiteplayer.spi.MediaIoResolverProvider"
provider = "io.github.yuroyami.kiteplayer.network.KtorMediaIoResolverProvider"
renamed = dict(re.findall(r"^(\S+) -> (\S+):$", open(mapping, encoding="utf-8").read(), re.M))
app = zipfile.ZipFile(apk)
dex = b"".join(app.read(name) for name in app.namelist() if re.fullmatch(r"classes\d*\.dex", name))
held = b"L" + provider.replace(".", "/").encode() + b";" in dex
service = f"META-INF/services/{interface}"
wrong = []
# The app logs this warning by its class name, whose rule comes with kiteplayer-core (#1127).
warning = "io.github.yuroyami.kiteplayer.PlaybackWarning$FrameDropping"
if renamed.get(warning, warning) != warning:
    wrong.append(f"R8 renamed {warning} to {renamed[warning]}")
if not network:
    if held:
        wrong.append(f"the app without the network module holds {provider}")
else:
    for name in (interface, provider):
        if renamed.get(name, name) != name:
            wrong.append(f"R8 renamed {name} to {renamed[name]}")
    if not held:
        wrong.append(f"R8 removed {provider}")
    if not optimized:
        lines = app.read(service).decode().split() if service in app.namelist() else []
        if provider not in lines:
            wrong.append(f"the app has no service file that names {provider}")
for line in wrong:
    print(line, file=sys.stderr)
if wrong:
    sys.exit(1)
print(f"R8_OK network={network} optimized={optimized}")
PY
}

for probe_enabled in false true; do
    if [[ "$probe_enabled" == true ]]; then probe_variant=with-network; else probe_variant=without-network; fi
    probe_build="$probe_consumer/build/$probe_variant"
    mkdir -p "$probe_build/probe-logs"
    probe_gradle=("$probe_gradlew" -p "$probe_consumer" --no-daemon --no-configuration-cache --no-parallel
        "-PwithNetwork=$probe_enabled" "-PkiteplayerVersion=$probe_version"
        "-PverificationRepository=$probe_repository" "-PprobeUrl=$probe_url" "-PexpectNetwork=$probe_enabled")
    if [[ "$probe_refresh" == true ]]; then probe_gradle+=(--refresh-dependencies); fi
    # The isolated build has no local.properties of its own; reuse the maintainer's configured SDK.
    if [[ -d "$probe_sdk" ]]; then probe_gradle=(env "ANDROID_HOME=$probe_sdk" "${probe_gradle[@]}"); fi
    if selected jvm; then
        run_probe "$probe_build/probe-logs/jvm.log" "${probe_gradle[@]}" runJvmProbe
    fi
    if selected macos; then
        "${probe_gradle[@]}" linkReleaseExecutableMacosArm64
        run_probe "$probe_build/probe-logs/macos.log" \
            "$probe_build/bin/macosArm64/releaseExecutable/network-probe.kexe" "$probe_url" "$probe_enabled"
    fi
    if selected ios; then
        "${probe_gradle[@]}" linkReleaseExecutableIosSimulatorArm64
        xcrun simctl bootstatus "$probe_simulator" -b
        run_probe "$probe_build/probe-logs/ios.log" xcrun simctl spawn "$probe_simulator" \
            "$probe_build/bin/iosSimulatorArm64/releaseExecutable/network-probe.kexe" "$probe_url" "$probe_enabled"
    fi
    if selected wasm; then
        "${probe_gradle[@]}" wasmJsProductionExecutableCompileSync
        # Kotlin prefixes generated names with project paths. Identify the executable by the
        # actual startup call; imported helpers and library modules are not runnable entry points.
        probe_entries=()
        while IFS= read -r probe_entry; do probe_entries+=("$probe_entry"); done < <(
            grep -rl --include='*.mjs' 'exports\._start()' \
                "$probe_build/compileSync/wasmJs/main/productionExecutable/optimized"
        )
        [[ ${#probe_entries[@]} -eq 1 ]] || { echo 'Expected one optimized Wasm entry point' >&2; exit 1; }
        run_probe "$probe_build/probe-logs/wasm.log" "$probe_node" "${probe_entries[0]}" \
            "$probe_url" "$probe_enabled"
    fi
    if android_selected; then
        "${probe_gradle[@]}" -PwithAndroid=true "-PdontOptimize=$([[ "$probe_optimize" == true ]] && echo false || echo true)" \
            :android-app:assembleRelease
        probe_apk="$probe_build/android-app/outputs/apk/release/android-app-release.apk"
        # An actual R8 mapping must exist; a debug or unminified build is not this proof.
        [[ -s "$probe_build/android-app/outputs/mapping/release/mapping.txt" ]] || {
            echo 'The Android release did not produce an R8 mapping' >&2; exit 1;
        }
        check_r8 "$probe_build/android-app/outputs/mapping/release/mapping.txt" "$probe_apk" "$probe_enabled" "$probe_optimize"
        if [[ "$probe_build_only" == true ]]; then continue; fi
        probe_app=io.github.yuroyami.kiteplayer.verification.network
        probe_run_id="$(date +%s)-$$-$probe_enabled"
        probe_encoded_url="$(printf '%s' "$probe_url" | base64 | tr -d '\n')"
        "$probe_adb" -s "$probe_android_serial" install -r "$probe_apk"
        "$probe_adb" -s "$probe_android_serial" shell am force-stop "$probe_app"
        # Base64 keeps URL punctuation out of the remote shell's argument parser.
        "$probe_adb" -s "$probe_android_serial" shell am start -W \
            -n "$probe_app/.ProbeActivity" --es urlBase64 "$probe_encoded_url" \
            --es expectedIo "$probe_enabled" --es runId "$probe_run_id"
        probe_log="$probe_build/probe-logs/android.log"
        probe_android_passed=false
        for probe_attempt in {1..45}; do
            "$probe_adb" -s "$probe_android_serial" logcat -d -v raw -s KiteNetworkProbe:I > "$probe_log"
            if grep -q "NETWORK_PROBE_ANDROID_FAILED run=$probe_run_id " "$probe_log"; then
                cat "$probe_log"; exit 1
            fi
            if grep -q "NETWORK_PROBE_ANDROID_OK run=$probe_run_id expectedIo=$probe_enabled" "$probe_log"; then
                probe_android_passed=true
                break
            fi
            sleep 1
        done
        cat "$probe_log"
        [[ "$probe_android_passed" == true ]] || { echo 'Android probe did not complete' >&2; exit 1; }
        grep -q "WARNING_NAME run=$probe_run_id FrameDropping$" "$probe_log" || {
            echo 'The minified app gives a warning another name than FrameDropping' >&2; exit 1;
        }
    fi
done
