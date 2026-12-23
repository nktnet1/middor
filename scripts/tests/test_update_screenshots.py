import importlib.util
from pathlib import Path
import struct
import subprocess
import tempfile
import unittest
from unittest.mock import patch
import xml.etree.ElementTree as ET
import zlib

spec = importlib.util.spec_from_file_location(
    "update_screenshots", Path(__file__).resolve().parents[1] / "update-screenshots.py"
)
update = importlib.util.module_from_spec(spec)
spec.loader.exec_module(update)


def make_png(width=2, height=3, colour=1):
    def chunk(kind, data):
        return struct.pack(">I", len(data)) + kind + data + struct.pack(">I", zlib.crc32(kind + data))

    header = struct.pack(">IIBBBBB", width, height, 8, 0, 0, 0, 0)
    pixels = (b"\x00" + bytes([colour]) * width) * height
    return (
        update.PNG_SIGNATURE
        + chunk(b"IHDR", header)
        + chunk(b"IDAT", zlib.compress(pixels))
        + chunk(b"IEND", b"")
    )


def element(package, text="", description="", **attributes):
    return ET.Element("node", {
        "package": package,
        "text": text,
        "content-desc": description,
        "enabled": "true",
        "bounds": "[0,0][100,100]",
        **attributes,
    })


class FakeDevice:
    """A prepared test device that models the expected screen transitions."""

    clock = update.CLOCK_PACKAGES[0]

    def __init__(self, single_app=False, consent_button="Continue", modern=False,
                 touch_mode="Blocked", overlay_mode="allow", emulator=True, uid_mode=None):
        self.scene = None
        self.single_app = single_app
        self.consent_button = consent_button
        self.single_label = update.SINGLE_APP[int(modern)]
        self.entire_label = update.ENTIRE_SCREEN[int(modern)]
        self.picker_title = update.PICKER_TITLES[int(modern)]
        self.captures = []
        self.capture_settings = []
        self.images = []
        self.touch_mode = touch_mode
        self.overlay_mode = overlay_mode
        self.uid_mode = uid_mode
        self.emulator = emulator
        self.mode_changes = []
        self.overlay_changes = []
        self.projection = update.PACKAGE
        self.log = "Preview frame ready after 200ms\nPreview visible=true type=2038"
        self.stopped = False
        self.cleaned = False
        self.installs = []

    def launch(self, *args):
        self.scene = "clock" if self.clock in args else "landing"

    def shell(self, *args):
        if args == ("getprop", "ro.build.version.sdk"):
            return "36"
        if args == ("getprop", "sys.boot_completed"):
            return "1"
        if args == ("pm", "list", "packages"):
            return f"package:{self.clock}"
        if args == ("pidof", update.PACKAGE):
            return "1234"
        if args == ("dumpsys", "media_projection"):
            return self.projection
        if args == ("dumpsys", "activity", "activities"):
            return f"topResumedActivity=ActivityRecord{{ u0 {self.clock}/.DeskClock}}"
        if args == ("appops", "get", "--user", "current", update.PACKAGE, update.OVERLAY_OP):
            uid = f"Uid mode: {update.OVERLAY_OP}: {self.uid_mode}\n" if self.uid_mode else ""
            mode = (f"{update.OVERLAY_OP}: {self.overlay_mode}; time=+1s"
                    if self.overlay_mode else "No operations.\nDefault mode: default")
            return uid + mode
        if args[:2] == ("appops", "set"):
            if args[2:-1] != ("--user", "current", update.PACKAGE, update.OVERLAY_OP):
                raise AssertionError(f"Unexpected app-op modification: {args}")
            if not self.emulator:
                raise AssertionError("The script must not change permissions on a physical device")
            self.overlay_mode = args[-1]
            self.overlay_changes.append(self.overlay_mode)
            return ""
        raise AssertionError(f"Unexpected shell call: {args}")

    def run(self, *args, **kwargs):
        if args[:1] == ("install",):
            self.installs.append((args, kwargs))
            return b"Success"
        if args[:1] == ("logcat",):
            return self.log.encode()
        if args == ("exec-out", "screencap", "-p"):
            scene = self.scene
            if scene == "consent":
                scene += ":single" if self.single_app else ":entire"
            self.captures.append(scene)
            self.capture_settings.append((self.touch_mode, self.overlay_mode))
            data = make_png(colour=len(self.captures))
            self.images.append(data)
            return data
        raise AssertionError(f"Unexpected ADB call: {args}")

    def read_ui(self):
        root = ET.Element("hierarchy")
        if self.scene == "clock":
            root.append(element(self.clock, description="Stopwatch"))
        elif self.scene == "landing":
            root.extend([
                element(update.PACKAGE, update.START_BUTTON),
                element(update.PACKAGE, description="Settings"),
                element(update.PACKAGE, description="Help"),
            ])
        elif self.scene == "settings":
            root.extend([
                element(update.PACKAGE, "Permissions"),
                element(update.PACKAGE, "Touch mode"),
                element(update.PACKAGE, self.touch_mode),
                element(update.PACKAGE, "Flip Horizontally", bounds="[10,110][150,130]"),
                element(update.PACKAGE, "Rotate 180°", bounds="[10,210][150,230]"),
                element(update.PACKAGE, checked="true", bounds="[200,100][250,140]",
                        **{"class": "android.widget.Switch"}),
                element(update.PACKAGE, checked="false", bounds="[200,200][250,240]",
                        **{"class": "android.widget.Switch"}),
            ])
        elif self.scene == "touch-mode-menu":
            root.extend(element(update.PACKAGE, mode) for mode in update.TOUCH_MODES)
        elif self.scene == "help":
            root.append(element(update.PACKAGE, "Instructions"))
        elif self.scene == "consent":
            root.extend([
                element(update.SYSTEM_UI, "Allow Middor to share or record?"),
                element(update.SYSTEM_UI, self.single_label if self.single_app else self.entire_label),
                element(update.SYSTEM_UI, self.consent_button),
            ])
        elif self.scene == "scope-menu":
            root.extend([
                element(update.SYSTEM_UI, self.single_label),
                element(update.SYSTEM_UI, self.entire_label),
            ])
        elif self.scene == "picker":
            root.extend([
                element(update.SYSTEM_UI, self.picker_title),
                element(update.SYSTEM_UI, "Clock"),
            ])
        else:
            raise AssertionError(f"Unexpected UI dump during {self.scene}")
        return root

    def tap(self, node):
        label = node.get("text") or node.get("content-desc")
        if self.scene == "clock":
            self.assert_label(label, "Stopwatch")
        elif self.scene == "landing":
            if label == update.START_BUTTON and (
                self.touch_mode != "Blocked"
                or (self.overlay_mode != "allow" and self.uid_mode != "allow")
            ):
                raise AssertionError("Mirroring needs Blocked mode and overlay permission")
            self.scene = {
                "Settings": "settings", "Help": "help", update.START_BUTTON: "consent",
            }[label]
        elif self.scene == "settings":
            self.assert_label(label, self.touch_mode)
            self.scene = "touch-mode-menu"
        elif self.scene == "touch-mode-menu":
            if label not in update.TOUCH_MODES:
                raise AssertionError(f"Unexpected touch mode {label}")
            self.touch_mode = label
            self.mode_changes.append(label)
            self.scene = "settings"
        elif self.scene == "consent" and label == self.entire_label:
            self.scene = "scope-menu"
        elif self.scene == "scope-menu":
            self.assert_label(label, self.single_label)
            self.single_app = True
            self.scene = "consent"
        elif self.scene == "consent" and self.single_app:
            self.assert_label(label, self.consent_button)
            self.scene = "picker"
        elif self.scene == "picker":
            self.assert_label(label, "Clock")
            self.scene = "mirror"
        else:
            raise AssertionError(f"Unexpected tap {label} on {self.scene}")

    @staticmethod
    def assert_label(actual, expected):
        if actual != expected:
            raise AssertionError(f"Unexpected label {actual}, expected {expected}")

    def back(self):
        if self.scene not in ("settings", "help"):
            raise AssertionError(f"Unexpected back on {self.scene}")
        self.scene = "landing"

    def stop_middor(self):
        self.stopped = True
        self.scene = "stopped"

    def is_emulator(self):
        return self.emulator

    def cleanup(self):
        self.cleaned = True


class ScreenshotTests(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)
        self.output = self.root / "phoneScreenshots"
        self.output.mkdir()
        self.staging = self.root / "staging"
        self.staging.mkdir()
        for name in update.SCREENSHOTS:
            (self.output / name).write_bytes(b"old image")
        (self.output / "unrelated.txt").write_text("keep me")
        sleep = patch.object(update.time, "sleep")
        sleep.start()
        self.addCleanup(sleep.stop)

    def assert_originals_unchanged(self):
        for name in update.SCREENSHOTS:
            self.assertEqual((self.output / name).read_bytes(), b"old image")

    def test_select_serial(self):
        header = "List of devices attached\n"
        self.assertEqual(update.select_serial(header + "emulator-5554\tdevice\n", None), "emulator-5554")
        listing = header + "emulator-5554\tdevice\nphone\tdevice\n"
        self.assertEqual(update.select_serial(listing, "phone"), "phone")
        for data, serial in (
            (listing, None), (header, None), (header, "phone"),
            (header + "phone\toffline\n", None), (header + "phone\tunauthorized\n", "phone"),
        ):
            with self.subTest(data=data, serial=serial), self.assertRaises(update.CaptureError):
                update.select_serial(data, serial)

    def test_adb_routes_commands_to_selected_device(self):
        with patch.object(update.subprocess, "run", return_value=subprocess.CompletedProcess(
            [], 0, stdout=make_png(), stderr=b""
        )) as run:
            device = update.Device("adb", "emulator-5554")
            self.assertEqual(device.run("exec-out", "screencap", "-p"), make_png())
            run.assert_called_once_with(
                ["adb", "-s", "emulator-5554", "exec-out", "screencap", "-p"],
                capture_output=True, timeout=30, check=False,
            )

    def test_emulator_detection(self):
        self.assertTrue(update.Device("adb", "emulator-5554").is_emulator())
        with patch.object(update.Device, "shell", side_effect=["", "1"]):
            self.assertTrue(update.Device("adb", "10.0.2.2:5555").is_emulator())
        with patch.object(update.Device, "shell", return_value=""):
            self.assertFalse(update.Device("adb", "physical-phone").is_emulator())

    def test_parse_overlay_appop_preserves_modes_and_uid_policy(self):
        for output, expected in (
            ("No operations.", ("default", None)),
            ("No operations.\nDefault mode: ignore", ("ignore", None)),
            ("SYSTEM_ALERT_WINDOW: allow; time=+2s", ("allow", None)),
            ("SYSTEM_ALERT_WINDOW: deny; rejectTime=+1s", ("deny", None)),
            ("Uid mode: SYSTEM_ALERT_WINDOW: allow\nSYSTEM_ALERT_WINDOW: default",
             ("default", "allow")),
            ("Uid mode: SYSTEM_ALERT_WINDOW: ignore", ("default", "ignore")),
            ("SYSTEM_ALERT_WINDOW: foreground", ("foreground", None)),
        ):
            with self.subTest(output=output):
                self.assertEqual(update.parse_overlay_appop(output), expected)
        for output in ("", "Error: Unknown package", "SYSTEM_ALERT_WINDOW: unknown"):
            with self.subTest(output=output), self.assertRaises(update.CaptureError):
                update.parse_overlay_appop(output)

    def test_node_matching_rejects_wrong_package_disabled_and_empty_bounds(self):
        root = ET.Element("hierarchy")
        root.extend([
            element("other.package", "Settings"),
            element(update.PACKAGE, description="Settings", enabled="false"),
            element(update.PACKAGE, "Settings", bounds="[0,0][0,0]"),
            element(update.PACKAGE, description="Settings", bounds="[10,20][50,60]"),
        ])
        node = update.find_node(root, update.PACKAGE, "Settings")
        self.assertEqual(update.bounds(node), (10, 20, 50, 60))
        with patch.object(update.Device, "shell") as shell:
            update.Device("adb", "phone").tap(node)
            shell.assert_called_once_with("input", "tap", "30", "40")

    def test_ui_dump_removes_stale_hierarchy_and_retries_transient_errors(self):
        device = update.Device("adb", "phone")
        with patch.object(device, "run", side_effect=[
            b"", b"UI hierarchy dumped", b"<hierarchy />",
        ]) as run:
            self.assertEqual(device.read_ui().tag, "hierarchy")
            self.assertEqual([call.args for call in run.call_args_list], [
                ("shell", "rm", "-f", device.ui_path),
                ("shell", "uiautomator", "dump", device.ui_path),
                ("exec-out", "cat", device.ui_path),
            ])
        tree = ET.Element("hierarchy")
        tree.append(element(update.PACKAGE, "Instructions"))
        with patch.object(device, "read_ui", side_effect=[ET.ParseError("incomplete"), tree]):
            self.assertIs(update.wait_for_ui(device, update.PACKAGE, "Instructions"), tree)

    def test_png_validation(self):
        good = make_png()
        self.assertEqual(update.png_size(good), (2, 3))
        corrupt = good[:-5] + bytes([good[-5] ^ 1]) + good[-4:]
        for data in (b"not png", good[:-12], corrupt, make_png(3, 2)):
            with self.subTest(data=data[:12]), self.assertRaises(update.CaptureError):
                update.png_size(data)

    def test_automatic_capture_stages_all_six_screens_before_replacement(self):
        for single_app, button, modern in (
            (False, "Continue", False), (True, "Start", False), (False, "Next", True),
        ):
            with self.subTest(single_app=single_app, button=button, modern=modern):
                device = FakeDevice(single_app=single_app, consent_button=button, modern=modern)
                screenshots = update.ScreenshotSet(device, self.staging)
                update.automatic_capture(device, screenshots)
                self.assert_originals_unchanged()
                self.assertEqual(device.mode_changes, [])
                self.assertEqual(device.overlay_changes, [])
                self.assertEqual(device.captures, [
                    "landing", "settings", "help", "consent:single", "picker", "mirror",
                ])
                screenshots.publish(self.output)
                for index, name in enumerate((
                    update.LANDING, update.SETTINGS, update.HELP,
                    update.CONSENT, update.PICKER, update.MIRROR,
                )):
                    self.assertEqual((self.output / name).read_bytes(), device.images[index])
                    (self.output / name).write_bytes(b"old image")
        self.assertEqual((self.output / "unrelated.txt").read_text(), "keep me")

    def test_automatic_capture_temporarily_prepares_a_fresh_emulator(self):
        for mode, overlay, emulator, uid, expected_overlay_changes in (
            ("Remapped", None, True, None, ["allow", "default"]),
            ("Pass-through", "ignore", True, None, ["allow", "ignore"]),
            ("Blocked", "deny", True, None, ["allow", "deny"]),
            ("Remapped", "allow", False, None, []),
            ("Remapped", "default", True, "allow", []),
        ):
            with self.subTest(mode=mode, overlay=overlay, emulator=emulator, uid=uid):
                device = FakeDevice(touch_mode=mode, overlay_mode=overlay, emulator=emulator, uid_mode=uid)
                screenshots = update.ScreenshotSet(device, self.staging)
                update.automatic_capture(device, screenshots)
                self.assertEqual(device.captures, [
                    "landing", "settings", "help", "consent:single", "picker", "mirror",
                ])
                self.assertEqual(device.capture_settings[1], (mode, overlay))
                self.assertEqual(device.capture_settings[-1][0], "Blocked")
                self.assertTrue(device.capture_settings[-1][1] == "allow" or uid == "allow")
                self.assertEqual(device.touch_mode, mode)
                self.assertEqual(device.overlay_mode, (overlay or "default"))
                self.assertEqual(device.uid_mode, uid)
                expected_mode_changes = ["Blocked", mode] if mode != "Blocked" else []
                self.assertEqual(device.mode_changes, expected_mode_changes)
                self.assertEqual(device.overlay_changes, expected_overlay_changes)
                self.assert_originals_unchanged()

    def test_no_automatic_permission_grant_on_a_physical_phone_or_restricted_uid(self):
        for emulator, uid, message in (
            (False, None, "Grant Middor's Overlay permission"),
            (True, "ignore", "UID-level overlay restriction"),
        ):
            with self.subTest(emulator=emulator, uid=uid):
                device = FakeDevice(touch_mode="Remapped", overlay_mode="default",
                                    emulator=emulator, uid_mode=uid)
                screenshots = update.ScreenshotSet(device, self.staging)
                with self.assertRaisesRegex(update.CaptureError, message):
                    update.automatic_capture(device, screenshots)
                self.assertEqual(device.captures, ["landing", "settings"])
                self.assertEqual(device.mode_changes, [])
                self.assertEqual(device.overlay_changes, [])
                self.assert_originals_unchanged()

    def test_failed_mode_switch_still_restores_original_settings(self):
        device = FakeDevice(touch_mode="Remapped", overlay_mode="ignore")
        screenshots = update.ScreenshotSet(device, self.staging)
        select = update.select_touch_mode

        def fail_after_switch(device, tree, target):
            select(device, tree, target)
            if target == "Blocked":
                raise update.CaptureError("mode switch failed")

        with patch.object(update, "select_touch_mode", side_effect=fail_after_switch):
            with self.assertRaisesRegex(update.CaptureError, "mode switch failed"):
                update.automatic_capture(device, screenshots)
        self.assertEqual(device.touch_mode, "Remapped")
        self.assertEqual(device.mode_changes, ["Blocked", "Remapped"])
        self.assertEqual(device.overlay_changes, ["allow", "ignore"])
        self.assert_originals_unchanged()

    def test_failed_permission_grant_restores_appop_without_switching_mode(self):
        device = FakeDevice(touch_mode="Remapped", overlay_mode="deny")
        screenshots = update.ScreenshotSet(device, self.staging)
        set_appop = update.set_overlay_appop

        def fail_after_grant(device, mode):
            result = set_appop(device, mode)
            if mode == "allow":
                raise update.CaptureError("permission verification failed")
            return result

        with patch.object(update, "set_overlay_appop", side_effect=fail_after_grant):
            with self.assertRaisesRegex(update.CaptureError, "permission verification failed"):
                update.automatic_capture(device, screenshots)
        self.assertEqual(device.touch_mode, "Remapped")
        self.assertEqual(device.mode_changes, [])
        self.assertEqual(device.overlay_mode, "deny")
        self.assertEqual(device.overlay_changes, ["allow", "deny"])
        self.assertTrue(device.stopped)
        self.assert_originals_unchanged()

    def test_interrupt_during_mirror_restores_original_settings(self):
        device = FakeDevice(touch_mode="Pass-through", overlay_mode="default")
        screenshots = update.ScreenshotSet(device, self.staging)
        with patch.object(update, "wait_for_mirror", side_effect=KeyboardInterrupt):
            with self.assertRaises(KeyboardInterrupt):
                update.automatic_capture(device, screenshots)
        self.assertEqual(device.touch_mode, "Pass-through")
        self.assertEqual(device.overlay_mode, "default")
        self.assertTrue(device.stopped)
        self.assert_originals_unchanged()

    def test_failed_mode_restoration_does_not_skip_permission_restoration(self):
        device = FakeDevice(touch_mode="Remapped", overlay_mode="default")
        screenshots = update.ScreenshotSet(device, self.staging)
        with patch.object(update, "restore_touch_mode", side_effect=update.CaptureError("UI unavailable")):
            with self.assertRaisesRegex(update.CaptureError, "Could not restore capture device settings"):
                update.automatic_capture(device, screenshots)
        self.assertEqual(device.captures[-1], "mirror")
        self.assertEqual(device.overlay_changes, ["allow", "default"])
        self.assertEqual(device.overlay_mode, "default")
        self.assert_originals_unchanged()

    def test_wrong_flip_is_rejected(self):
        device = FakeDevice()
        device.scene = "settings"
        with self.assertRaisesRegex(update.CaptureError, "Flip Horizontally off"):
            update.require_switch(device.read_ui(), "Flip Horizontally", False)

    def test_consent_never_continues_with_entire_screen_or_another_app_selected(self):
        device = FakeDevice(single_app=False)
        device.scene = "consent"
        with patch.object(device, "tap", side_effect=lambda node: setattr(device, "scene", "consent")):
            with patch.object(update, "wait_for_ui", return_value=device.read_ui()):
                with self.assertRaisesRegex(update.CaptureError, "single-app sharing consent"):
                    update.single_app_dialog(device)
        device.single_app = True
        tree = device.read_ui()
        for node in tree.iter("node"):
            if "Middor" in node.get("text", ""):
                node.set("text", "Allow another app to share or record?")
        with patch.object(device, "read_ui", return_value=tree):
            with self.assertRaisesRegex(update.CaptureError, "single-app sharing consent"):
                update.single_app_dialog(device)

    def test_mirror_wait_rejects_stopped_or_inactive_projection(self):
        device = FakeDevice()
        device.projection = "null"
        with self.assertRaises(update.CaptureError):
            update.wait_for_mirror(device, "1234", device.clock, timeout=0)
        device.projection = update.PACKAGE
        device.log += "\nStopped mirror"
        with self.assertRaises(update.CaptureError):
            update.wait_for_mirror(device, "1234", device.clock, timeout=0)

    def test_incomplete_or_inconsistent_capture_preserves_previous_images(self):
        device = FakeDevice()
        screenshots = update.ScreenshotSet(device, self.staging)
        screenshots.capture(update.LANDING)
        with patch.object(device, "run", return_value=make_png(3, 4)):
            with self.assertRaisesRegex(update.CaptureError, "Display size changed"):
                screenshots.capture(update.CONSENT)
        with self.assertRaisesRegex(update.CaptureError, "Not all screenshots"):
            screenshots.publish(self.output)
        self.assert_originals_unchanged()

    def test_guided_cancellation_preserves_previous_images(self):
        screenshots = update.ScreenshotSet(FakeDevice(), self.staging)
        with patch("builtins.input", side_effect=["", "q"]):
            with self.assertRaisesRegex(update.CaptureError, "cancelled"):
                update.guided_capture(screenshots.device, screenshots)
        self.assert_originals_unchanged()

    def test_guided_capture_produces_the_same_screenshot_set(self):
        screenshots = update.ScreenshotSet(FakeDevice(), self.staging)
        with patch("builtins.input", return_value=""):
            update.guided_capture(screenshots.device, screenshots)
        self.assert_originals_unchanged()
        screenshots.publish(self.output)
        for index, name in enumerate(update.SCREENSHOTS):
            self.assertEqual((self.output / name).read_bytes(), screenshots.device.images[index])

    def test_main_builds_installs_captures_and_cleans_up(self):
        for fail in (False, True):
            device = FakeDevice(touch_mode="Remapped", overlay_mode="default")
            with (
                patch.object(update.sys, "argv", ["update-screenshots.py", "--serial", "emulator-5554"]),
                patch.object(update, "adb_path", return_value="adb"),
                patch.object(update, "run_adb", return_value=b"List of devices attached\nemulator-5554\tdevice\n"),
                patch.object(update, "Device", return_value=device) as selected,
                patch.object(update.subprocess, "run") as build,
                patch.object(update, "ROOT", self.root),
                patch.object(update, "OUTPUT", self.output),
                patch.object(update, "APK", self.root / "app-debug.apk"),
            ):
                if fail:
                    device.projection = "null"
                    with patch.object(update, "wait_for_mirror", side_effect=update.CaptureError("mirror failed")):
                        self.assertEqual(update.main(), 1)
                    self.assert_originals_unchanged()
                else:
                    self.assertEqual(update.main(), 0)
                    for name in update.SCREENSHOTS:
                        self.assertEqual(update.png_size((self.output / name).read_bytes()), (2, 3))
                        (self.output / name).write_bytes(b"old image")
                selected.assert_called_once_with("adb", "emulator-5554")
                build.assert_called_once_with(
                    [str(self.root / ("gradlew.bat" if update.os.name == "nt" else "gradlew")), ":app:assembleDebug"],
                    cwd=self.root, check=True,
                )
                self.assertEqual(device.installs, [
                    (("install", "-r", str(self.root / "app-debug.apk")), {"timeout": 180}),
                ])
                self.assertTrue(device.stopped)
                self.assertTrue(device.cleaned)
                self.assertEqual(device.touch_mode, "Remapped")
                self.assertEqual(device.overlay_mode, "default")
                self.assertFalse(list(self.root.glob(".middor-screenshots-*")))


if __name__ == "__main__":
    unittest.main()
