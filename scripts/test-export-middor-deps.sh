#!/usr/bin/env bash
# Exercise the dependency exporter without downloading packages or contacting Google.
set -euo pipefail
here=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd -P)
source "$here/export-middor-deps.sh"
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
# The default must belong to --project even when invoked from another directory.
mkdir -p "$work/project with spaces" "$work/invocation"
project=$(cd "$work/project with spaces" && pwd -P)
invocation=$(cd "$work/invocation" && pwd -P)
(
    cd "$invocation"
    [[ $(export_output_path "$project" '') == "$project/build/middor-deps-export" ]]
    [[ $(export_output_path "$project" 'custom export') == "$invocation/custom export" ]]
    mkdir -p "$project/build/middor-deps-export"
    if (export_output_path "$project" ''); then die 'Accepted an existing output directory'; fi
    ln -s "$work/missing" "$invocation/dangling"
    if (export_output_path "$project" dangling); then die 'Accepted a dangling output symlink'; fi
)

# AGP may register release packaging tasks without a release unit-test task.
cat > "$work/gradle-tasks.log" <<'TASKS'
> Task :listExportTasks
EXPORT_TASK :spotlessApply
EXPORT_TASK :checkFormatting
> Task :app:listExportTasks
EXPORT_TASK :app:assembleDebug
EXPORT_TASK :app:assembleRelease
EXPORT_TASK :app:bundleRelease
EXPORT_TASK :app:assembleDebugAndroidTest
EXPORT_TASK :app:testDebugUnitTest
EXPORT_TASK :app:lint
EXPORT_TASK :app:lintDebug
EXPORT_TASK :app:lintRelease
EXPORT_TASK :app:lintAnalyzeRelease
EXPORT_TASK :other:testReleaseUnitTest
EXPORT_TASK :app:testReleaseUnitTestCoverage
TASKS
cat > "$work/expected-tasks" <<'TASKS'
:spotlessApply
:checkFormatting
:app:assembleDebug
:app:assembleRelease
:app:bundleRelease
:app:assembleDebugAndroidTest
:app:testDebugUnitTest
:app:lint
:app:lintDebug
:app:lintRelease
TASKS
export_tasks "$work/gradle-tasks.log" > "$work/actual-tasks" 2> "$work/task-selection.log"
diff -u "$work/expected-tasks" "$work/actual-tasks"
grep -Fxq 'Skipping unavailable optional task: :app:testReleaseUnitTest' "$work/task-selection.log"

# Include release tests when present, but never duplicate them or match a prefix.
printf '%s\n' 'EXPORT_TASK :app:testReleaseUnitTest' 'EXPORT_TASK :app:testReleaseUnitTest' >> "$work/gradle-tasks.log"
export_tasks "$work/gradle-tasks.log" > "$work/actual-tasks"
sed '/^:app:testDebugUnitTest$/a\
:app:testReleaseUnitTest
' "$work/expected-tasks" > "$work/expected-with-release-test"
diff -u "$work/expected-with-release-test" "$work/actual-tasks"

# No formatting, instrumentation or variant lint tasks is a valid configuration.
sed -e '/^EXPORT_TASK :spotlessApply$/d' -e '/^EXPORT_TASK :checkFormatting$/d' \
    -e '/^EXPORT_TASK :app:assembleDebugAndroidTest$/d' -e '/^EXPORT_TASK :app:lintDebug$/d' \
    -e '/^EXPORT_TASK :app:lintRelease$/d' "$work/gradle-tasks.log" > "$work/minimal-tasks.log"
export_tasks "$work/minimal-tasks.log" > "$work/actual-tasks"
sed -e '/^:spotlessApply$/d' -e '/^:checkFormatting$/d' -e '/^:app:assembleDebugAndroidTest$/d' \
    -e '/^:app:lintDebug$/d' -e '/^:app:lintRelease$/d' "$work/expected-with-release-test" > "$work/expected-minimal"
diff -u "$work/expected-minimal" "$work/actual-tasks"

# A missing essential check or failed discovery must not produce a partial task list.
sed '/^EXPORT_TASK :app:testDebugUnitTest$/d' "$work/gradle-tasks.log" > "$work/missing-required.log"
if export_tasks "$work/missing-required.log" > "$work/actual-tasks"; then die 'Accepted missing debug unit tests'; fi
[[ ! -s "$work/actual-tasks" ]]
: > "$work/gradle-tasks.log"
if export_tasks "$work/gradle-tasks.log" > "$work/actual-tasks"; then die 'Accepted empty task discovery'; fi
[[ ! -s "$work/actual-tasks" ]]
printf '%s\n' 'Exporter regression checks passed'
