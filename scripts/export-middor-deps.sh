#!/usr/bin/env bash
# Export a relocatable Linux x86-64 build and test environment from a Middor checkout.
# Host code supports the Bash 3.2 shipped with macOS. Worker code runs on Linux.
set -euo pipefail

say() { printf '%s\n' "$*" >&2; }
die() { say "Error: $*"; exit 1; }
need() { command -v "$1" >/dev/null 2>&1 || die "Missing command: $1"; }

usage() {
    cat <<'EOF'
Usage: bash scripts/export-middor-deps.sh [options] --accept-android-licenses

Run from the Middor checkout, or provide --project PATH.
  --project PATH       Project checkout (default: current directory)
  --output PATH        New output directory (default: PROJECT/build/middor-deps-export)
  --native             Use native Linux x86-64 instead of Docker
  --jdk-archive PATH   Reuse a Linux x86-64 JetBrains JDK 21 .tar.gz
  --part-bytes N       Maximum upload part size (default: 180000000 bytes)
  --jobs N             Gradle worker limit (default: 2)
  --accept-android-licenses
                       Confirm you have read and accept Android SDK licenses
                       (including beta/canary packages if required)
  --help               Show help

Default: a local Docker engine with linux/amd64 support on Linux or macOS.
Native mode needs Linux x86-64, curl, unzip, Python 3, Git and standard tools.
An Internet connection is required to download the project's actual dependencies.
Exports all resolvable project dependencies and builds debug/release APKs,
a release bundle, enabled instrumentation APKs, unit tests and lint offline.
Release signing is disabled only in the isolated export builds.
No installed SDK, Gradle, JDK or personal Gradle/Maven cache is required.
The exact compileSdk (including minor API levels) is installed from the
stable, beta or canary channel, in that order. No SDK version is substituted.
Android SDK analytics, Android CLI metrics, Kotlin usage metrics and Gradle
build scans are disabled in the worker.
EOF
}

fetch() {
    curl --fail --location --silent --show-error --retry 3 --connect-timeout 30 \
        --output "$2" "$1"
}

# Select a stable Linux command-line tools archive from Google's SDK repository.
select_cmdline_tools() {
    python3 - "$1" <<'PY'
import sys
import xml.etree.ElementTree as ET
from urllib.parse import urljoin

root = ET.parse(sys.argv[1]).getroot()
for element in root.iter():
    element.tag = element.tag.rsplit('}', 1)[-1]
choices = []
for package in root.iter('remotePackage'):
    if not package.get('path', '').startswith('cmdline-tools;'):
        continue
    if package.get('obsolete') == 'true':
        continue
    channel = package.find('channelRef')
    if channel is not None and channel.get('ref') != 'channel-0':
        continue
    if package.find('revision/preview') is not None:
        continue
    revision = tuple(int(package.findtext('revision/' + key, '0'))
                     for key in ('major', 'minor', 'micro'))
    for archive in package.findall('archives/archive'):
        if archive.findtext('host-os') != 'linux':
            continue
        if archive.findtext('host-arch', 'x86_64') not in ('x86_64', 'x64', 'amd64'):
            continue
        complete = archive.find('complete')
        if complete is None or complete.find('checksum') is None:
            continue
        checksum = complete.find('checksum')
        url = urljoin('https://dl.google.com/android/repository/', complete.findtext('url'))
        choices.append((revision, package.get('path') == 'cmdline-tools;latest',
                        url, checksum.text.strip(), complete.findtext('size')))
if not choices:
    sys.exit('No stable Linux Android SDK command-line tools archive found')
_, _, url, checksum, size = max(choices)
print(url, checksum, size)
PY
}

verify_download() {
    python3 - "$@" <<'PY'
import hashlib
import pathlib
import sys

path, expected, size = sys.argv[1:]
path = pathlib.Path(path)
if path.stat().st_size != int(size):
    sys.exit(f'Incorrect download size: {path.name}')
algorithm = {40: 'sha1', 64: 'sha256'}.get(len(expected))
if not algorithm:
    sys.exit('Unrecognised SDK repository checksum')
with path.open('rb') as stream:
    digest = hashlib.new(algorithm)
    for block in iter(lambda: stream.read(1024 * 1024), b''):
        digest.update(block)
if digest.hexdigest().lower() != expected.lower():
    sys.exit(f'Incorrect download checksum: {path.name}')
PY
}

# Support the literal SDK DSL used by Middor. Fail rather than silently install
# the wrong platform for a preview, extension or computed SDK declaration.
compile_sdk() {
    python3 - "$1" <<'PYSDK'
import pathlib
import re
import sys

source = pathlib.Path(sys.argv[1]).read_text(encoding='utf-8')
source = re.sub(r'/\*.*?\*/', '', source, flags=re.S)
source = re.sub(r'//[^\n]*', '', source)
legacy = re.findall(r'^\s*compileSdk\s*=\s*(\d+)[ \t]*$', source, flags=re.M)
expanded = re.findall(
    r'^\s*compileSdk\s*\{\s*version\s*=\s*release\(\s*(\d+)\s*\)'
    r'\s*(?:\{\s*minorApiLevel\s*=\s*(\d+)\s*\})?\s*\}',
    source, flags=re.M,
)
if len(re.findall(r'^\s*compileSdk\s*(?:=|\{)', source, flags=re.M)) != 1:
    sys.exit('Expected exactly one literal app compileSdk declaration')
if len(legacy) == 1:
    print(f'{legacy[0]}.0')
elif len(expanded) == 1:
    major, minor = expanded[0]
    print(f'{major}.{minor or "0"}')
else:
    sys.exit('Unsupported app compileSdk declaration')
PYSDK
}

# AGP's SDK downloader still reads the legacy license files, even when the
# current Android CLI does not need a separate --licenses invocation.
# Only called after explicit consent. Use the published license text and the
# same UTF-8 SHA-1 algorithm as the Android SDK repository library.
accept_repository_licenses() {
    python3 - "$1" "$ANDROID_HOME/licenses" <<'PYLICENSE'
import hashlib
import pathlib
import re
import sys
import xml.etree.ElementTree as ET

root = ET.parse(sys.argv[1]).getroot()
destination = pathlib.Path(sys.argv[2])
destination.mkdir(parents=True, exist_ok=True)
for license in root.iter():
    if license.tag.rsplit('}', 1)[-1] != 'license':
        continue
    name = license.get('id', '')
    if not re.fullmatch(r'[a-zA-Z0-9_-]+', name) or not license.text:
        sys.exit('Invalid license in Android SDK repository')
    digest = hashlib.sha1(license.text.encode('utf-8')).hexdigest()
    path = destination / name
    accepted = path.read_text(encoding='utf-8').splitlines() if path.exists() else []
    if digest not in accepted:
        accepted.append(digest)
        path.write_text('\n'.join(accepted) + '\n', encoding='utf-8')
    print(f'Accepted {name}: {digest}')
PYLICENSE
}

# Use the current CLI directly. The sdkmanager compatibility wrapper can
# translate --list and --licenses into commands with different output formats.
# Include all channels only as needed and never fall back to a lower API level.
platform_installed() {
    local sdk=$1
    [[ -f "$ANDROID_HOME/platforms/android-$sdk/android.jar" ]] ||
        [[ "$sdk" == *.0 && -f "$ANDROID_HOME/platforms/android-${sdk%.0}/android.jar" ]]
}

install_platform() {
    local tools=$1 sdk=$2 log=$3 android_cli='' channel package sdkmanager candidate
    local flags=() packages=()
    for candidate in "$tools/bin/android" "$tools/android"; do
        if [[ -x "$candidate" ]]; then android_cli=$candidate; break; fi
    done
    packages+=("android-$sdk")
    if [[ "$sdk" == *.0 ]]; then packages+=("android-${sdk%.0}"); fi
    for channel in stable beta canary; do
        for package in "${packages[@]}"; do
            say "Installing platforms/$package from the $channel channel..."
            if [[ -n "$android_cli" ]]; then
                flags=()
                if [[ "$channel" != stable ]]; then flags+=("--$channel"); fi
                # Ignore yes receiving SIGPIPE, but preserve the installer status.
                if (set +o pipefail; yes | "$android_cli" --no-metrics --sdk="$ANDROID_HOME" \
                        sdk install ${flags[@]+"${flags[@]}"} "platforms/$package") 2>&1 | tee -a "$log"; then
                    if platform_installed "$sdk"; then return 0; fi
                fi
            else
                sdkmanager="$tools/bin/sdkmanager"
                [[ -x "$sdkmanager" ]] || die 'No Android SDK installer found'
                case "$channel" in stable) flags=(--channel=0);; beta) flags=(--channel=1);; canary) flags=(--channel=3);; esac
                if (set +o pipefail; yes | "$sdkmanager" --sdk_root="$ANDROID_HOME" \
                        "${flags[@]}" --install "platforms;$package") 2>&1 | tee -a "$log"; then
                    if platform_installed "$sdk"; then return 0; fi
                fi
            fi
        done
    done
    die "Unable to install exact Android SDK platform $sdk from stable, beta or canary. See sdk-install.log"
}

setup_env() {
    local root=$1
    export HOME="$root/home"
    export GRADLE_USER_HOME="$root/gradle-home"
    export ANDROID_HOME="$root/sdk"
    export ANDROID_SDK_ROOT="$ANDROID_HOME"
    export ANDROID_USER_HOME="$HOME/.android"
    export DO_NOT_TRACK=1
    export JAVA_HOME="$root/jdk"
    export EXPORT_ROBO_MAVEN="$root/robolectric-maven"
    export EXPORT_ROBO_FLAT="$root/robolectric-flat"
    unset ANDROID_SDK_HOME ANDROID_NDK_HOME ANDROID_NDK_ROOT REPO_OS_OVERRIDE
    unset JAVA_OPTS GRADLE_OPTS JDK_JAVA_OPTIONS _JAVA_OPTIONS GRADLE_RO_DEP_CACHE
    unset KEYSTORE_PASSWORD KEY_ALIAS KEY_PASSWORD
    # Java's default user.home can be invalid for an arbitrary Docker UID.
    export JAVA_TOOL_OPTIONS="-Duser.home=\"$HOME\""
    export PATH="$JAVA_HOME/bin:$PATH"
    mkdir -p "$HOME" "$GRADLE_USER_HOME" "$ANDROID_HOME" "$ANDROID_USER_HOME" \
        "$EXPORT_ROBO_MAVEN" "$EXPORT_ROBO_FLAT"
    # Disable Android CLI metrics before its first invocation and opt out of
    # AGP/legacy SDK analytics in the isolated Android user directory.
    printf '%s\n' '--no-metrics' > "$HOME/.androidrc"
    printf '%s\n' '{"hasOptedIn":false}' > "$ANDROID_USER_HOME/analytics.settings"
    printf 'org.gradle.java.installations.auto-detect=false\norg.gradle.java.installations.auto-download=false\n' \
        > "$GRADLE_USER_HOME/gradle.properties"
    printf 'org.gradle.java.installations.fromEnv=JAVA_HOME\nkotlin.internal.collectFUSMetrics=false\n' \
        >> "$GRADLE_USER_HOME/gradle.properties"
    # Configure only the isolated builds. Never use or export release signing keys.
    cat > "$root/export.init.gradle" <<'GRADLE'
gradle.beforeProject { project ->
    project.pluginManager.withPlugin('com.android.application') {
        project.extensions.getByName('androidComponents').finalizeDsl({ android ->
            def release = android.buildTypes.findByName('release')
            if (release != null) {
                release.signingConfig = null
            }
        } as org.gradle.api.Action)
    }
    // List exact registered paths instead of parsing the human-readable task report.
    project.tasks.register('listExportTasks') {
        doLast {
            project.tasks.names.sort().each { name ->
                logger.lifecycle("EXPORT_TASK ${project.path == ':' ? '' : project.path}:${name}")
            }
        }
    }
    // Resolve external artifacts, not just dependency graphs. Project outputs are
    // built by the normal assemble/test/lint tasks rather than by this resolver.
    project.tasks.register('resolveExportDependencies') {
        doLast {
            def failures = []
            project.configurations.toList().findAll { it.canBeResolved }.sort { it.name }.each { configuration ->
                def path = "${project.path == ':' ? '' : project.path}:${configuration.name}"
                try {
                    def files = configuration.incoming.artifactView {
                        componentFilter { it instanceof org.gradle.api.artifacts.component.ModuleComponentIdentifier }
                    }.files.files
                    logger.lifecycle("Resolved ${path}: ${files.size()} external artifacts")
                } catch (Exception failure) {
                    logger.error("Failed to resolve ${path}", failure)
                    failures.add(path)
                }
            }
            if (!failures.empty) {
                throw new GradleException("Unresolved export configurations: ${failures.join(', ')}")
            }
        }
    }
    project.tasks.withType(org.gradle.api.tasks.testing.Test).configureEach {
        // Include the assertion and causal stack in the exported build log.
        testLogging {
            events 'failed'
            exceptionFormat = 'full'
            showCauses = true
            showStackTraces = true
        }
        systemProperty 'maven.repo.local', System.getenv('EXPORT_ROBO_MAVEN')
        systemProperty 'robolectric.dependency.repo.url', 'https://repo.maven.apache.org/maven2'
        if (System.getenv('EXPORT_OFFLINE') == '1') {
            systemProperty 'robolectric.offline', 'true'
            systemProperty 'robolectric.dependency.dir', System.getenv('EXPORT_ROBO_FLAT')
        }
    }
}
GRADLE
}

build() {
    local root=$1 jobs=$2
    shift 2
    cd "$root/project" || return 1
    bash ./gradlew --no-scan --no-daemon --no-configuration-cache --no-build-cache \
        --max-workers="$jobs" --console=plain --warning-mode=all --stacktrace \
        -Pkotlin.internal.collectFUSMetrics=false \
        --init-script "$root/export.init.gradle" "$@"
}

# Keep the essential Middor checks mandatory, but discover variant-specific tasks.
# AGP does not necessarily register unit or instrumentation tests for every build type.
export_tasks() {
    local task_log=$1 task available
    available=$(sed -n 's/^EXPORT_TASK \(:[^[:space:]]*\)$/\1/p' "$task_log" | LC_ALL=C sort -u)
    [[ -n "$available" ]] || { say 'No registered Gradle tasks discovered'; return 1; }
    for task in :app:assembleDebug :app:assembleRelease :app:bundleRelease :app:testDebugUnitTest :app:lint; do
        if ! grep -Fxq "$task" <<< "$available"; then
            say "Required export task is not registered: $task"
            return 1
        fi
    done
    for task in :spotlessApply :checkFormatting; do
        if grep -Fxq "$task" <<< "$available"; then printf '%s\n' "$task"; fi
    done
    printf '%s\n' :app:assembleDebug :app:assembleRelease :app:bundleRelease
    while IFS= read -r task; do
        case "$task" in
            :app:assemble*AndroidTest) printf '%s\n' "$task" ;;
        esac
    done <<< "$available"
    while IFS= read -r task; do
        case "$task" in
            :app:test*UnitTest) printf '%s\n' "$task" ;;
        esac
    done <<< "$available"
    printf '%s\n' :app:lint
    for task in :app:lintDebug :app:lintRelease; do
        if grep -Fxq "$task" <<< "$available"; then printf '%s\n' "$task"; fi
    done
    for task in :app:assembleDebugAndroidTest :app:testReleaseUnitTest :app:lintRelease; do
        if ! grep -Fxq "$task" <<< "$available"; then say "Skipping unavailable optional task: $task"; fi
    done
    return 0
}

archive() {
    local destination=$1 root=$2
    shift 2
    tar -czf "$destination" -C "$root" "$@"
}

warm_worker() {
    local exchange=$1 workspace=$2 jobs=$3 root="$2/warm"
    local out="$exchange/out" url sdk cmdline_sha cmdline_size
    mkdir -p "$root" "$out"
    cp -a "$exchange/source" "$root/project"
    setup_env "$root"
    export EXPORT_OFFLINE=0

    # Read the daemon JVM URL from the checked-out project, not a guessed JDK version.
    url=$(sed -n 's/^toolchainUrl\.LINUX\.X86_64=//p' \
        "$root/project/gradle/gradle-daemon-jvm.properties" | sed 's/\\:/:/g' | tr -d '\r')
    [[ "$url" == https://* ]] || die 'Missing Linux x86-64 daemon JVM URL'
    say 'Downloading the project-pinned Linux JDK...'
    if [[ -f "$exchange/jdk-archive.tar.gz" ]]; then
        say 'Using the supplied Linux JDK archive'
        cp "$exchange/jdk-archive.tar.gz" "$root/jdk-download.tar.gz"
    else
        fetch "$url" "$root/jdk-download.tar.gz"
    fi
    mkdir -p "$JAVA_HOME"
    tar -xzf "$root/jdk-download.tar.gz" --strip-components=1 -C "$JAVA_HOME"
    rm "$root/jdk-download.tar.gz"
    [[ -x "$JAVA_HOME/bin/javac" ]] || die 'Downloaded JVM is not a JDK'
    "$JAVA_HOME/bin/java" -XshowSettings:properties -version > "$out/jdk-info.txt" 2>&1
    grep -Eq 'os\.arch = (amd64|x86_64)' "$out/jdk-info.txt" || die 'JDK is not x86-64'
    grep -Eq 'java\.vendor = JetBrains' "$out/jdk-info.txt" || die 'Expected JetBrains JDK'
    grep -Eq 'java\.specification\.version = 21$' "$out/jdk-info.txt" || die 'Expected JDK 21'
    # Record only useful version properties, not the full JVM property dump.
    grep -E '^[[:space:]]*(java\.vendor|java\.version|java\.runtime\.version|java\.specification\.version|os\.arch|os\.name) =' \
        "$out/jdk-info.txt" > "$root/jdk-info.filtered"
    mv "$root/jdk-info.filtered" "$out/jdk-info.txt"

    say 'Downloading Android SDK command-line tools...'
    fetch https://dl.google.com/android/repository/repository2-1.xml "$root/sdk-repository.xml"
    read -r url cmdline_sha cmdline_size < <(select_cmdline_tools "$root/sdk-repository.xml")
    fetch "$url" "$root/cmdline.zip"
    verify_download "$root/cmdline.zip" "$cmdline_sha" "$cmdline_size"
    unzip -q "$root/cmdline.zip" -d "$root/cmdline-unpacked"
    mkdir -p "$ANDROID_HOME/cmdline-tools"
    mv "$root/cmdline-unpacked/cmdline-tools" "$ANDROID_HOME/cmdline-tools/latest"
    rm "$root/cmdline.zip"
    sdk=$(compile_sdk "$root/project/app/build.gradle.kts") || die 'Cannot determine app compileSdk'
    printf 'compileSdk=%s\n' "$sdk" >> "$out/export-info.txt"
    accept_repository_licenses "$root/sdk-repository.xml" > "$out/sdk-licenses.log"
    install_platform "$ANDROID_HOME/cmdline-tools/latest" "$sdk" "$out/sdk-install.log"

    # Run the complete build matrix to download task-specific tools and runtime SDK JARs.
    # Also resolve configurations not otherwise reached by these tasks.
    say 'Resolving and running the Middor build online...'
    if build "$root" "$jobs" listExportTasks 2>&1 | tee "$out/gradle-tasks.log"; then
        export_tasks "$out/gradle-tasks.log" > "$out/tasks.txt" || die 'Cannot select export tasks. See gradle-tasks.log'
    else
        die 'Gradle task discovery failed. See gradle-tasks.log'
    fi
    local tasks=() task online=0
    while IFS= read -r task; do tasks+=("$task"); done < "$out/tasks.txt"
    if build "$root" "$jobs" --continue "${tasks[@]}" 2>&1 | tee "$out/online-build.log"; then
        online=0
    else
        online=$?
        say "Online build failed ($online). Exporting whatever was resolved for diagnosis."
    fi
    local resolution=0
    build "$root" "$jobs" --continue resolveExportDependencies 2>&1 | tee "$out/online-resolve.log" || resolution=$?
    printf '%s\n' "$resolution" > "$out/online-resolve-exit-code.txt"
    if [[ $resolution != 0 ]]; then
        say "Online dependency resolution failed ($resolution). See online-resolve.log."
    fi
    printf '%s\n' "$online" > "$out/online-exit-code.txt"
    build "$root" "$jobs" --stop >/dev/null 2>&1 || true

    [[ -d "$GRADLE_USER_HOME/caches/modules-2" ]] || die 'Gradle module cache was not populated'
    [[ -d "$GRADLE_USER_HOME/wrapper/dists" ]] || die 'Gradle wrapper cache was not populated'
    [[ -d "$EXPORT_ROBO_MAVEN/org/robolectric" ]] || say 'Warning: no Robolectric runtime SDK jars were downloaded'
    say 'Creating portable archives...'
    archive "$out/gradle-deps.tar.gz" "$GRADLE_USER_HOME" \
        --exclude='*.lock' --exclude='gc.properties' caches/modules-2
    archive "$out/gradle-wrapper.tar.gz" "$GRADLE_USER_HOME" \
        --exclude='*.lck' --exclude='*.lock' --exclude='*.part' wrapper/dists
    archive "$out/android-sdk.tar.gz" "$ANDROID_HOME" \
        --exclude='./cmdline-tools' --exclude='./.temp' --exclude='./.downloadIntermediates' \
        --exclude='./.knownPackages' .
    archive "$out/jdk-linux-x64.tar.gz" "$root" jdk
    archive "$out/robolectric-maven.tar.gz" "$EXPORT_ROBO_MAVEN" .
    # Record package coordinates without host-specific absolute paths.
    find "$ANDROID_HOME" -name source.properties -type f ! -path '*/cmdline-tools/*' | sort | \
        while IFS= read -r props; do
            printf '%s\n' "${props#"$ANDROID_HOME/"}"
            grep -E '^Pkg\.(Revision|Desc|Path)=' "$props" || true
        done > "$out/sdk-packages.txt"
    cp "$root/project/gradle/wrapper/gradle-wrapper.properties" "$out/gradle-wrapper.properties"
    # Verification must use only the archives, not the warmed Gradle installation.
    cd "$workspace"
    rm -rf "$root"
}

verify_worker() {
    local exchange=$1 workspace=$2 jobs=$3 root="$2/verify" out="$1/out"
    local jar name status=0 task
    local tasks=()
    mkdir -p "$root"
    cp -a "$exchange/source" "$root/project"
    setup_env "$root"
    export EXPORT_OFFLINE=1
    say 'Restoring exported archives into a fresh environment...'
    tar -xzf "$out/jdk-linux-x64.tar.gz" -C "$root"
    tar -xzf "$out/gradle-deps.tar.gz" -C "$GRADLE_USER_HOME"
    tar -xzf "$out/gradle-wrapper.tar.gz" -C "$GRADLE_USER_HOME"
    tar -xzf "$out/android-sdk.tar.gz" -C "$ANDROID_HOME"
    tar -xzf "$out/robolectric-maven.tar.gz" -C "$EXPORT_ROBO_MAVEN"
    # Robolectric's offline resolver expects flat Maven-style JAR filenames.
    while IFS= read -r -d '' jar; do
        name=${jar##*/}
        [[ ! -e "$EXPORT_ROBO_FLAT/$name" ]] || die "Duplicate Robolectric jar: $name"
        ln -s "$jar" "$EXPORT_ROBO_FLAT/$name"
    done < <(find "$EXPORT_ROBO_MAVEN" -type f -name '*.jar' -print0)
    while IFS= read -r task; do tasks+=("$task"); done < "$out/tasks.txt"
    say 'Running the same checks from the restored archives in offline mode...'
    if build "$root" "$jobs" --offline --continue -Pandroid.builder.sdkDownload=false \
            "${tasks[@]}" 2>&1 | tee "$out/offline-build.log"; then
        status=0
    else
        status=$?
    fi
    printf '%s\n' "$status" > "$out/offline-exit-code.txt"
    local resolution=0
    build "$root" "$jobs" --offline --continue -Pandroid.builder.sdkDownload=false \
        resolveExportDependencies 2>&1 | tee "$out/offline-resolve.log" || resolution=$?
    printf '%s\n' "$resolution" > "$out/offline-resolve-exit-code.txt"
    if [[ $status != 0 ]]; then return "$status"; fi
    return "$resolution"
}

# Resolve the output against the selected checkout, not the invocation directory.
# Keep a caller-supplied path relative to the invocation directory as before.
export_output_path() {
    local project=$1 output=$2 parent
    if [[ -z "$output" ]]; then output="$project/build/middor-deps-export"; fi
    mkdir -p "$(dirname "$output")" || return 1
    parent=$(cd "$(dirname "$output")" && pwd -P) || return 1
    output="$parent/$(basename "$output")"
    [[ ! -e "$output" && ! -L "$output" ]] || die "Output already exists: $output"
    printf '%s\n' "$output"
}

# Split completed archives and record SHA-256 for every upload file.
# Python is used only in the Linux worker, not on the macOS host.
finalize_worker() {
    python3 - "$1/out" "$2" <<'PY'
import hashlib
import pathlib
import sys

out = pathlib.Path(sys.argv[1])
limit = int(sys.argv[2])
chunk = 1024 * 1024
for archive in sorted(out.glob('*.tar.gz')):
    if archive.stat().st_size <= limit:
        continue
    parts = (archive.stat().st_size + limit - 1) // limit
    width = max(3, len(str(parts - 1)))
    with archive.open('rb') as source:
        for i in range(parts):
            part = archive.with_name(f'{archive.name}.part-{i:0{width}d}')
            remaining = limit
            with part.open('xb') as target:
                while remaining:
                    block = source.read(min(chunk, remaining))
                    if not block:
                        break
                    target.write(block)
                    remaining -= len(block)
    archive.unlink()
with (out / 'SHA256SUMS').open('w', encoding='utf-8') as manifest:
    for file in sorted(out.iterdir()):
        if not file.is_file() or file.name == 'SHA256SUMS':
            continue
        digest = hashlib.sha256()
        with file.open('rb') as stream:
            for block in iter(lambda: stream.read(chunk), b''):
                digest.update(block)
        manifest.write(f'{digest.hexdigest()}  {file.name}\n')
PY
}

# Allow the regression tests to exercise worker functions without starting an export.
if [[ ${BASH_SOURCE[0]} != "$0" ]]; then return; fi

# Internal worker entry point. The host creates the isolated workspace.
if [[ ${1:-} == --worker ]]; then
    shift
    [[ $(uname -s) == Linux && $(uname -m) == x86_64 ]] || die 'Worker must be Linux x86-64'
    phase=$1; shift
    case "$phase" in
        warm) warm_worker "$@" ;;
        verify) verify_worker "$@" ;;
        finalize) finalize_worker "$@" ;;
        *) die "Unknown worker phase: $phase" ;;
    esac
    exit
fi

export DO_NOT_TRACK=1
project=$PWD
output=''
part_bytes=180000000
jobs=2
native=0
accepted=0
jdk_archive=''
while [[ $# -gt 0 ]]; do
    case "$1" in
        --project|--output|--part-bytes|--jobs|--jdk-archive)
            [[ $# -ge 2 && -n "$2" ]] || die "Missing value for $1"
            case "$1" in
                --project) project=$2 ;;
                --output) output=$2 ;;
                --part-bytes) part_bytes=$2 ;;
                --jobs) jobs=$2 ;;
                --jdk-archive) jdk_archive=$2 ;;
            esac
            shift 2 ;;
        --native) native=1; shift ;;
        --accept-android-licenses) accepted=1; shift ;;
        --help|-h) usage; exit 0 ;;
        *) die "Unknown option: $1" ;;
    esac
done
[[ $accepted == 1 ]] || die 'Read the Android SDK licenses and pass --accept-android-licenses'
[[ "$part_bytes" =~ ^[1-9][0-9]*$ && "$jobs" =~ ^[1-9][0-9]*$ ]] || die 'Part size and job count must be positive integers'
need git
if [[ -n "$jdk_archive" ]]; then
    [[ -f "$jdk_archive" ]] || die "JDK archive not found: $jdk_archive"
fi
project=$(cd "$project" && pwd -P)
[[ -f "$project/gradlew" && -f "$project/app/build.gradle.kts" && -f "$project/gradle/gradle-daemon-jvm.properties" ]] \
    || die 'Not a supported Middor checkout'
[[ $(git -C "$project" rev-parse --show-toplevel | (IFS= read -r p; cd "$p" && pwd -P)) == "$project" ]] \
    || die 'Select the root of the Git checkout'
output=$(export_output_path "$project" "$output")

if [[ $native == 1 ]]; then
    [[ $(uname -s) == Linux && $(uname -m) == x86_64 ]] || die '--native requires Linux x86-64. Use Docker on macOS or ARM Linux.'
    for cmd in curl unzip python3 tar gzip; do need "$cmd"; done
else
    need docker
    docker info >/dev/null 2>&1 || die 'Start the local Docker engine first'
fi

work=$(mktemp -d "${TMPDIR:-/tmp}/middor-deps-export.XXXXXXXX")
work=$(cd "$work" && pwd -P)
volume=''
cleanup() {
    local status=$?
    trap - EXIT
    if [[ -n "$volume" ]]; then docker volume rm "$volume" >/dev/null 2>&1 || true; fi
    if [[ -d "$work/out" ]]; then
        if [[ -e "$output" || -L "$output" ]] || ! mv "$work/out" "$output"; then
            say "Could not move results. They remain in $work/out"
            exit 1
        fi
        say "Export files: $output"
    fi
    rm -rf "$work"
    exit "$status"
}
trap cleanup EXIT
trap 'exit 130' INT
trap 'exit 143' TERM
mkdir -p "$work/source" "$work/out"
cp "$0" "$work/export.sh"
if [[ -n "$jdk_archive" ]]; then cp "$jdk_archive" "$work/jdk-archive.tar.gz"; fi

# Include unstaged changes and untracked test sources, without copying local caches.
# Source code stays in the temporary workspace and is never included in the archives.
git -C "$project" ls-files -z --cached > "$work/source-files"
# Restrict new untracked files to build inputs, so prior exports are not recopied.
git -C "$project" ls-files -z --others --exclude-standard -- \
    app/src gradle buildSrc build-logic scripts '*.gradle' '*.gradle.kts' gradle.properties \
    >> "$work/source-files"
while IFS= read -r -d '' path; do
    case "$path" in
        local.properties|*/local.properties|*.jks|*.keystore|*.p12|.env|.env.*|*/.env|*/.env.*|.gradle/*|*/.gradle/*|build/*|*/build/*) continue ;;
    esac
    [[ ! -L "$project/$path" ]] || die "Unexpected source symlink: $path"
    [[ -f "$project/$path" ]] || continue
    mkdir -p "$work/source/$(dirname "$path")"
    cp -p "$project/$path" "$work/source/$path"
done < "$work/source-files"
{
    printf 'commit='; git -C "$project" rev-parse HEAD
    if [[ -n $(git -C "$project" status --porcelain) ]]; then
        printf 'working_tree=modified\n'
    else
        printf 'working_tree=clean\n'
    fi
    printf 'target=linux/amd64\nscope=all-project-build-dependencies\n'
    printf 'android_cli_metrics=disabled\nandroid_sdk_analytics=opted_out\ngradle_build_scan=disabled\nkotlin_usage_metrics=disabled\n'
    if [[ $native == 1 ]]; then printf 'offline_network_isolated=no\n'; else printf 'offline_network_isolated=yes\n'; fi
} > "$work/out/export-info.txt"

if [[ $native == 0 ]]; then
    say 'Preparing a Linux x86-64 Docker worker...'
    image=$(docker build --platform linux/amd64 --quiet - <<'DOCKERFILE'
FROM ubuntu:24.04
RUN apt-get update && DEBIAN_FRONTEND=noninteractive apt-get install -y --no-install-recommends \
    ca-certificates curl unzip zip git python3 libstdc++6 libgcc-s1 zlib1g \
    libfontconfig1 libfreetype6 libx11-6 libxext6 libxi6 libxrender1 libxtst6 \
    libgl1 libasound2t64 libncurses6 && rm -rf /var/lib/apt/lists/*
DOCKERFILE
    )
    volume=$(docker volume create)
    docker run --rm --platform linux/amd64 -v "$volume:/work" "$image" \
        chown "$(id -u):$(id -g)" /work
    # The Linux volume avoids case-insensitive macOS filesystems for SDK and cache data.
    docker_args=(--rm --platform linux/amd64 --user "$(id -u):$(id -g)"
        -v "$work:/exchange" -v "$volume:/work")
    worker() {
        local network=$1 phase=$2; shift 2
        docker run "${docker_args[@]}" --network "$network" "$image" \
            bash /exchange/export.sh --worker "$phase" /exchange "$@"
    }
else
    mkdir -p "$work/linux"
    worker() {
        local network=$1 phase=$2; shift 2
        bash "$work/export.sh" --worker "$phase" "$work" "$@"
    }
fi

workspace=/work
[[ $native == 0 ]] || workspace="$work/linux"
# Keep incomplete exports and logs, but never report them as a successful verification.
worker bridge warm "$workspace" "$jobs"
verify_status=0
worker none verify "$workspace" "$jobs" || verify_status=$?
# The finalizer only reads the archives and does not need network access.
worker none finalize "$part_bytes"
if [[ $(cat "$work/out/online-exit-code.txt") != 0 ||
      $(cat "$work/out/online-resolve-exit-code.txt") != 0 || $verify_status != 0 ]]; then
    say 'Export created, but build verification failed. Review the online/offline logs.'
    exit 1
fi
say 'Online and restored offline checks passed. Upload all archive files/parts and SHA256SUMS.'
