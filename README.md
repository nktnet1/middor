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

Choose **Touch mode** in Settings before mirroring:

- **Remapped** (default): gestures follow flips and rotations and replay when
  you lift your fingers.
- **Blocked**: view-only mirroring.
- **Pass-through**: interact directly with the screen beneath the mirror
  using the original touch positions.

For Remapped and Pass-through, enable **Middor Touch** in Android
Accessibility settings.

For usage instructions, see [Discussion #2](https://github.com/nktnet1/middor/discussions/2).

## Keep screen on

Enable **Keep screen on** in Settings before starting the mirror to prevent
automatic screen timeout while mirroring in any touch mode.
It is disabled by default. Stopping the mirror restores normal screen timeout
behaviour, and you can still lock your device manually.

## Floating menu

**Draggable** is the default menu position, starting at the top right.
Drag the floating Middor icon to move it. Its last dragged position is saved.
Choose a fixed corner under **Menu position** in Settings to keep the icon in place.
Tap the icon to open or hide the menu, or tap outside to dismiss it.
Outside touches keep the usual behaviour for the selected touch mode.
Menu actions:

- **Flip Horizontally** and **Rotate 180°**: apply changes to the current mirror
  session immediately, without closing the menu or changing saved preferences.
- **Close**: stop mirroring.

## Permissions

- <b>SYSTEM_ALERT_WINDOW</b>: to draw the mirror overlay in Blocked mode
- <b>FOREGROUND_SERVICE</b>: to run the mirror service continuously while the overlay is active
- <b>FOREGROUND_SERVICE_MEDIA_PROJECTION</b>: for capturing the screen content of the underlying app
- <b>BIND_ACCESSIBILITY_SERVICE</b>: for Middor Touch in Remapped and Pass-through modes
- <b>POST_NOTIFICATIONS</b>: (optional) to display the mirror service notification with additional actions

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
