# Refreshing phone screenshots

`update-screenshots.py` rebuilds Middor's debug APK, installs it on an ADB device, and captures the
six PNGs in `metadata/en-US/images/phoneScreenshots/`. The README and app-store metadata use the
same filenames, including the real Android sharing dialog, app picker and mirrored Clock app.

## Prepare a capture device

- Install Python 3.10+, Android SDK Platform-Tools (`adb`) and the project's Gradle/SDK requirements.
- Use an unlocked, dedicated Android phone or emulator running Android 14 QPR2 or newer
  (Android 15+ recommended). Use English, dark system theme, and portrait orientation.
  A 1080 × 2400 display with normal font scaling is recommended to match the existing assets.
  A density of 360 dpi helps keep the new Settings rows visible without scrolling.
- Install the AOSP or Google Clock app. Open its Stopwatch tab and leave the stopwatch paused.
- Prepare Middor with Start on Launch off, Start Delay at 0, Flip Horizontally on, Rotate 180° off,
  and the default Draggable menu position. Use the System (dark) or Dark theme.
- Grant the notification permission if you want the notification visible during mirroring.
  On a physical test phone, grant Middor the overlay permission for automatic capture.
  On an emulator, the script can temporarily grant that permission when needed.
  Guided capture uses the configured touch mode and its usual permissions.

Use a clean test device without personal apps, messages or notifications, as the app picker and
status bar are included in the screenshots. The script installs the debug build over an existing
compatible debug installation and does not uninstall apps or clear data.

## Capture the screenshots

On a prepared emulator, refresh all the screenshots automatically, including with Middor's default
Remapped touch mode:

```sh
./scripts/update-screenshots.py
```

Automatic mode uses visible UI labels rather than fixed tap coordinates. It captures Settings before
temporarily selecting Blocked mode, which avoids UI Automator interfering with the accessibility-based
touch modes. It also temporarily allows Middor's overlay app-op on emulators if needed. The original
touch mode and overlay app-op are restored after the mirror is stopped, including on capture failure
or cancellation. The automatic path does not write Android's enabled accessibility-service list.
No other application's permissions are changed.

If a version or OEM changes Android's UI, use guided mode to navigate and confirm each screen manually:

```sh
./scripts/update-screenshots.py --guided
```

Automatic mode selects Android's single-app option and waits for Middor to render the live mirror
before capturing Clock. Keep the device unlocked and do not interact with it during automatic capture.

Use `--serial <device-serial>` to select one of several connected devices, or set `ANDROID_SERIAL`.
Run the script from any working directory using its path in the repository.

All six PNGs are validated and staged before replacing the old screenshots. A failed or cancelled
capture leaves the existing screenshots unchanged. The script stops Middor on exit to release the
mirror. If the device disconnects and temporary settings cannot be restored, the script reports the
failed cleanup. Check those settings on the test device before the next run. Review the resulting
images before committing them for a release.

The script's host-side tests can be run without an Android device:

```sh
python3 -B -m unittest discover -s scripts/tests
```
