# Refreshing phone screenshots

`update-screenshots.py` rebuilds Middor's debug APK, installs it on an ADB device, and captures the
six PNGs in `metadata/en-US/images/phoneScreenshots/`. The README and app-store metadata use the
same filenames, including the real Android sharing dialog, app picker and mirrored Clock app.

## Capture device requirements

- Install Python 3.10+, Android SDK Platform-Tools (`adb`) and the project's Gradle/SDK requirements.
- Use an unlocked, dedicated Android phone or emulator running Android 14 QPR2 or newer
  (Android 15+ recommended) with English and portrait orientation.
  A 1080 × 2400 display with normal font scaling is recommended to match the existing assets.
- Have one of the AOSP or Google Clock apps installed. The script opens its Stopwatch tab and pauses
  a running stopwatch if the pause control is visible.
- Use system dark mode if you want the Android sharing dialog, picker and Clock to match Middor's
  dark capture theme. The script does not change the device's system appearance.
- On a physical test phone, grant Middor the overlay permission for automatic capture. On emulators
  the script temporarily grants it when needed. Notification permission is optional and unchanged.

Use a clean test device without personal apps, messages or notifications, as the app picker and
status bar are included in the screenshots. The script installs the debug build over an existing
compatible debug installation and does not uninstall apps or clear data.

## Capture the screenshots

With an unlocked emulator connected, refresh all six screenshots without configuring Middor or
opening Clock yourself:

```sh
./scripts/update-screenshots.py
```

Automatic mode stops the debug app and creates a reversible screenshot profile in Middor's private
DataStore preferences using `run-as`. The profile selects Dark theme, Blocked touch mode, horizontal
flip, no 180° rotation, no startup delay, Start on Launch off and the default Draggable menu position.
None of those preferences need to be selected manually or located in the Settings screen. The
Settings screenshot shows the same capture profile used by the mirror, not existing user preferences.

Blocked mode avoids UI Automator interfering with the accessibility-based touch modes. On emulators
the script temporarily allows Middor's overlay app-op when needed. The original preferences file is
restored byte for byte and the original overlay app-op is restored after the mirror stops, including
on capture failure or cancellation. The script does not clear app data or write Android's enabled
accessibility-service list. No other application's permissions are changed.

The script uses visible UI labels for navigation and Android's real single-app sharing dialog, then
waits for Middor to render the live mirror. Keep the device unlocked and do not interact with it
during automatic capture.

If a version or OEM changes Android's UI, use guided mode to navigate and confirm each screen manually:

```sh
./scripts/update-screenshots.py --guided
```

Guided mode uses the existing preferences and permissions. If you want to reproduce the automatic
profile manually, enable horizontal flip, disable rotation and Start on Launch, choose a zero start
delay and grant the permissions required by your chosen touch mode.

Use `--serial <device-serial>` to select one of several connected devices, or set `ANDROID_SERIAL`.
Run the script from any working directory using its path in the repository.

All six PNGs are validated and staged before replacing the old screenshots. A failed or cancelled
capture leaves the existing screenshots unchanged. Preferences and the temporary overlay permission
must be restored successfully before the new screenshots are published.

If the device disconnects or the host script is forcibly terminated, the original preferences and
permission backup remain in Middor's private app directory. Reconnect the same device and Android
user, ensure no capture is running, and restore the backup before opening Middor or capturing again:

```sh
./scripts/update-screenshots.py --restore-only
```

Do not uninstall Middor or clear its app data while an unfinished backup exists. A recovery run does
not build, install or capture screenshots. Review the resulting images before committing them for
a release.

The script's host-side tests can be run without an Android device:

```sh
python3 -B -m unittest discover -s scripts/tests
```
