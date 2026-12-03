#!/usr/bin/env bash
# Exercise the SDK installer without downloading packages or contacting Google.
set -euo pipefail
here=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd -P)
source "$here/export-middor-test-deps.sh"
work=$(mktemp -d "${TMPDIR:-/tmp}/middor-export-test.XXXXXXXX")
trap 'rm -rf "$work"' EXIT

check_sdk() {
    printf '%s\n' "$1" > "$work/build.gradle.kts"
    [[ $(compile_sdk "$work/build.gradle.kts") == "$2" ]]
}
check_sdk 'compileSdk = 37' 37.0
check_sdk 'compileSdk { version = release(37) { minorApiLevel = 1 } }' 37.1
check_sdk 'compileSdk { version = release(37) }' 37.0
check_sdk 'compileSdk { version = release(37) { minorApiLevel = 2 } }' 37.2
printf '%s\n' 'compileSdk { version = preview("Next") }' > "$work/build.gradle.kts"
if compile_sdk "$work/build.gradle.kts"; then die 'Accepted unsupported SDK DSL'; fi
printf '%s\n' 'compileSdk { version = release(37) { sdkExtension = 2 } }' > "$work/build.gradle.kts"
if compile_sdk "$work/build.gradle.kts"; then die 'Accepted unsupported SDK extension'; fi

setup_env "$work/worker"
[[ $(cat "$HOME/.androidrc") == --no-metrics ]]
[[ $(cat "$ANDROID_USER_HOME/analytics.settings") == '{"hasOptedIn":false}' ]]
[[ $DO_NOT_TRACK == 1 ]]
grep -Fxq 'kotlin.internal.collectFUSMetrics=false' "$GRADLE_USER_HOME/gradle.properties"

cat > "$work/repository.xml" <<'XML'
<repository><license id="android-sdk-license">Test license</license></repository>
XML
accept_repository_licenses "$work/repository.xml" > "$work/licenses.log"
accept_repository_licenses "$work/repository.xml" >> "$work/licenses.log"
python3 - "$ANDROID_HOME/licenses/android-sdk-license" <<'PY'
import hashlib
import pathlib
import sys
assert pathlib.Path(sys.argv[1]).read_text().splitlines() == [hashlib.sha1(b'Test license').hexdigest()]
PY

mkdir -p "$work/tools/bin"
export TEST_CALLS="$work/calls.log"
cat > "$work/tools/bin/android" <<'MOCK'
#!/usr/bin/env bash
set -eu
[[ $1 == --no-metrics && $2 == "--sdk=$ANDROID_HOME" ]]
[[ $3 == sdk && $4 == install ]]
shift 4
printf '%s\n' "$*" >> "$TEST_CALLS"
[[ $* == '--beta platforms/android-37.1' ]] || exit 1
mkdir -p "$ANDROID_HOME/platforms/android-37.1"
touch "$ANDROID_HOME/platforms/android-37.1/android.jar"
MOCK
chmod +x "$work/tools/bin/android"
install_platform "$work/tools" 37.1 "$work/install.log"
[[ $(cat "$TEST_CALLS") == $'platforms/android-37.1\n--beta platforms/android-37.1' ]]
# An unavailable minor SDK must never be replaced with the base platform.
: > "$TEST_CALLS"
if (install_platform "$work/tools" 37.2 "$work/install.log"); then
    die 'Installed the wrong SDK minor version'
fi
[[ $(cat "$TEST_CALLS") == $'platforms/android-37.2\n--beta platforms/android-37.2\n--canary platforms/android-37.2' ]]

# A genuine older sdkmanager uses semicolon-delimited package names.
rm "$work/tools/bin/android"
cat > "$work/tools/bin/sdkmanager" <<'MOCK'
#!/usr/bin/env bash
set -eu
[[ $1 == "--sdk_root=$ANDROID_HOME" && $3 == --install ]]
[[ $2 == --channel=3 && $4 == 'platforms;android-37.2' ]] || exit 1
mkdir -p "$ANDROID_HOME/platforms/android-37.2"
touch "$ANDROID_HOME/platforms/android-37.2/android.jar"
MOCK
chmod +x "$work/tools/bin/sdkmanager"
install_platform "$work/tools" 37.2 "$work/install.log"
printf '%s\n' 'Exporter SDK regression checks passed'
