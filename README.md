# Middor

<div align="center">

[<img src="./misc/badges/github.svg" alt="Get it on GitHub" width="260px" />](https://github.com/nktnet1/middor/releases)
[<img src="./misc/badges/obtainium.svg" alt="Get it on Obtainium" width="260px" />](https://apps.obtainium.imranr.dev/redirect?r=obtainium://add/https://github.com/nktnet1/middor)
[<img src="./misc/badges/openapk.svg" alt="Get it on OpenAPK" width="260px" />](https://www.openapk.net/middor/org.nktnet.middor/)
[<img src="./misc/badges/f-droid.svg" alt="Get it on F-Droid" width="260px" />](https://f-droid.org/packages/org.nktnet.middor)
[<img src="./misc/badges/izzy-on-droid.svg" alt="Get it on IzzyOnDroid" width="260px" />](https://apt.izzysoft.de/fdroid/index/apk/org.nktnet.middor)

</div>

Middor is a free and open-source Android application for mirroring apps on your device.

With built-in support for horizontal flip and 180° rotation, Middor can be used to:

- Display apps on a HUD
- Project content onto a car windscreen (e.g. Google Maps navigation)
- View mirrored images and videos

Middor only supports devices running Android 14 QPR2 or higher, as it
relies on the single app screen sharing feature.

For more details, see
[Android 14 - App Screen Sharing](https://developer.android.com/about/versions/14/features/app-screen-sharing).

## Touch mode

Choose **Touch mode** in Settings before starting the mirror:

- **Remapped** (default): interact with the mirrored image using transformed
  touch coordinates. Gestures follow flips and rotations and replay when you
  lift your fingers. Enable **Middor Touch** in Android Accessibility settings.
- **Blocked**: view the mirrored image without sending touches on it to the
  underlying app. Requires overlay permission, not accessibility.
- **Pass-through**: interact directly with the application underneath the mirror
  using original physical touch coordinates. Taps, swipes, long presses and
  multitouch are native rather than replayed. Enable **Middor Touch** for its
  trusted overlay. The mirror stays opaque and the close button remains touchable.

In Pass-through mode, touches act on the actual screen beneath the mirror and
will not necessarily correspond to the mirrored image, particularly when it is
flipped, rotated or showing another app. Touch feedback and tap duration are
available only in Remapped mode.

Existing enabled Touch Controls preferences migrate to Remapped and disabled
preferences migrate to Blocked. Resetting preferences selects Remapped. Restart
the mirror to apply a different mode.

For usage instructions, see [Discussion #2](https://github.com/nktnet1/middor/discussions/2).

## Keep screen on

Enable **Keep screen on** in Settings before starting the mirror to prevent
automatic screen timeout while mirroring in any touch mode.
It is disabled by default. Stopping the mirror restores normal screen timeout
behaviour, and you can still lock your device manually.

## Permissions

- <b>SYSTEM_ALERT_WINDOW</b>: for the application overlay in Blocked mode
- <b>FOREGROUND_SERVICE</b>: to run the mirror service continuously while the overlay is active
- <b>FOREGROUND_SERVICE_MEDIA_PROJECTION</b>: for capturing the screen content of the underlying app
- <b>BIND_ACCESSIBILITY_SERVICE</b>: for user-enabled trusted overlays in Remapped
  and Pass-through mode. Gesture interception and replay are used only in Remapped mode.
- <b>POST_NOTIFICATIONS</b>: (optional) to display the mirror service notification with additional actions

## Manual device verification

On Android 14 QPR2 and newer, including devices with different window policies:

- Start Blocked with accessibility disabled and overlay permission granted.
  Confirm touches on the mirror are consumed and the close button stops it.
- Start Remapped with Middor Touch enabled. Check transformed taps, swipes, long
  presses and multitouch, including cancellation and rotation recovery.
- Check that missing or revoked required permissions prevent starting each mode.
  Remapped and Pass-through should work without application overlay permission.
- Start Pass-through with Middor Touch enabled. Confirm native input reaches the
  actual coordinates under a fully opaque mirror without Middor requesting touch
  exploration or replaying gestures. Test taps, swipes, long presses and multitouch.
- In every mode, test all four close-button corners in portrait and landscape,
  including navigation bars, cutouts and preview replacement. In Pass-through,
  confirm the button consumes its own touches without blocking other locations.
- Change the selected mode while a session is active and confirm the current
  session keeps its original routing. Stop and start to apply the new mode.
  Confirm touch feedback and tap duration are enabled only for Remapped.
- Stop via the close button, notification and Android screen-sharing controls.
  Disable Middor Touch during an accessibility-hosted session. Confirm all
  mirror and control windows are removed and normal input returns.
- With and without Keep screen on, check the actual screen timeout during
  mirroring and after stopping. Manual locking must still work.

## Contact

- support@middor.nktnet.org

## License

This project is licensed under the GNU Affero General Public License v3.0 or later.

See the [LICENSE](./LICENSE) file for details.

## Screenshots

<div align="center">
  <img src="./metadata/en-US/images/phoneScreenshots/001.landing-screen.png" width="275px" alt="Phone Screenshot 1" />&nbsp;
  <img src="./metadata/en-US/images/phoneScreenshots/002.landing-screen-start.png" width="275px" alt="Phone Screenshot 2"/>&nbsp;
  <img src="./metadata/en-US/images/phoneScreenshots/003.landing-screen-app-selection.png" width="275px" alt="Phone Screenshot 3" />&nbsp;
  <img src="./metadata/en-US/images/phoneScreenshots/004.clock-app-flipped.png" width="275px" alt="Phone Screenshot 4" />&nbsp;
  <img src="./metadata/en-US/images/phoneScreenshots/005.settings-screen.png" width="275px" alt="Phone Screenshot 5" />&nbsp;
  <img src="./metadata/en-US/images/phoneScreenshots/006.help-screen.png" width="275px" alt="Phone Screenshot 6" />
</div>
