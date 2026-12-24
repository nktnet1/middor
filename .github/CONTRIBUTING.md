# Contributing

## Verification

Run checks from the repository root using JDK 21, the Android SDK and Python
3.11 or newer.

```bash
python3 -m unittest discover -s scripts -p 'test_*.py'
python3 -m unittest discover -s scripts/tests -p 'test_*.py'
./gradlew :app:testDebugUnitTest :app:lint :app:lintRelease --warning-mode=all
./gradlew :app:assembleDebug :app:assembleRelease :app:bundleRelease
```

[Android CI](./workflows/tests.yaml) checks app, build and script changes on
pull requests and pushes to main. It can also be run manually. The optimised
release build on branches is unsigned, so CI does not need the release keystore.

Robolectric's instrumented Android runtimes are cached separately from Gradle.
CI verifies SHA-512 checksums before tests, repairs missing or damaged files
from the Google Maven Central mirror or Maven Central, and retries failed
downloads rather than test assertions. Update
`scripts/ci/prefetch_robolectric.py` when changing the Robolectric version or
the SDK levels used by the tests.

Metadata-only changes skip Android CI. If branch protection requires this
check on every PR, remove the PR path filter so the check is not left pending.

## Releases

The [release workflow](./workflows/release.yaml) reruns Android and script checks
on the exact tagged commit, builds signed release and debug APKs, verifies their
signatures and checks the release R8 mapping. Only a `v*` tag can create a draft
GitHub release. Publication uses the APKs from that build rather than rebuilding
them in a job with release permissions.

Configure the following repository secrets:

- `RELEASE_KEYSTORE_BASE64`: the base64-encoded release keystore.
- `KEYSTORE_PASSWORD`: the keystore password.
- `KEY_ALIAS`: the signing key alias.
- `KEY_PASSWORD`: the signing key password.

Local release builds without signing credentials produce unsigned APKs and
bundles. For a signed release, provide all three signing environment variables,
put the keystore at `app/keystore.jks`, and build with
`-PrequireReleaseSigning=true --no-configuration-cache`. Android Studio's
injected signing configuration is also supported. Never commit the keystore
or passwords.

A manual release run on a branch still verifies and builds signed APKs, but
does not create a GitHub release. The signed APK and matching R8 mapping are
available as workflow artifacts. Keep the mapping for release crash diagnostics.

The workflow creates a draft, not a published release. Complete the manual
upgrade, touch mode and screen-sharing smoke checks before publishing it.
