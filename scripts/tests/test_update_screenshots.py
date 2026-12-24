import base64
import importlib.util
from pathlib import Path
import shlex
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

# Golden PreferenceMap generated independently with AndroidX DataStore 1.3.0's PreferencesProto.
CAPTURE_PROFILE = base64.b64decode(
    "CiQKGnVzZXJfc2V0dGluZ3MudGhlbWVfb3B0aW9uEgYqBERBUksKIwoddXNlcl9zZXR0aW5ncy5z"
    "dGFydF9vbl9sYXVuY2gSAggACiIKHHVzZXJfc2V0dGluZ3Mua2VlcF9zY3JlZW5fb24SAggACiUK"
    "H3VzZXJfc2V0dGluZ3MuZmxpcF9ob3Jpem9udGFsbHkSAggBCh8KGXVzZXJfc2V0dGluZ3MudXBz"
    "aWRlX2Rvd24SAggACiYKIHVzZXJfc2V0dGluZ3MucmVtb3ZlX3N5c3RlbV9iYXJzEgIIAAonCiF1"
    "c2VyX3NldHRpbmdzLnN0YXJ0X2RlbGF5X3NlY29uZHMSAhgACiUKGHVzZXJfc2V0dGluZ3MudG91"
    "Y2hfbW9kZRIJKgdCTE9DS0VECiIKHHVzZXJfc2V0dGluZ3MudG91Y2hfZmVlZGJhY2sSAggACjIK"
    "I3VzZXJfc2V0dGluZ3MuY2xvc2VfYnV0dG9uX3Bvc2l0aW9uEgsqCURSQUdHQUJMRQolChx1c2Vy"
    "X3NldHRpbmdzLmNsb3NlX2J1dHRvbl94EgUVAACAPwolChx1c2VyX3NldHRpbmdzLmNsb3NlX2J1"
    "dHRvbl95EgUVAAAAAAogChp1c2VyX3NldHRpbmdzLnRhcF9kdXJhdGlvbhICGCg="
)
ORIGINAL_PREFERENCES = update.encode_preferences({
    "user_settings.theme_option": "LIGHT",
    "user_settings.start_on_launch": True,
    "user_settings.flip_horizontally": False,
    "user_settings.upside_down": True,
    "user_settings.remove_system_bars": True,
    "user_settings.start_delay_seconds": 30,
    "user_settings.touch_mode": "PASSTHROUGH",
    "user_settings.close_button_position": "BOTTOM_LEFT",
    "unknown.preference": "Keep these original bytes",
})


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
    """A test device that models private files, permissions and screen transitions."""

    clock = update.CLOCK_PACKAGES[0]

    def __init__(self, single_app=False, consent_button="Continue", modern=False,
                 preferences=ORIGINAL_PREFERENCES, overlay_mode="allow", emulator=True,
                 uid_mode=None, stopwatch_running=False, middor_installed=True):
        self.scene = None
        self.single_app = single_app
        self.consent_button = consent_button
        self.single_label = update.SINGLE_APP[int(modern)]
        self.entire_label = update.ENTIRE_SCREEN[int(modern)]
        self.picker_title = update.PICKER_TITLES[int(modern)]
        self.captures = []
        self.capture_settings = []
        self.images = []
        self.original_preferences = preferences
        self.private_dirs = {"files", update.PREFERENCES_DIR}
        self.private_files = {"files/unrelated.txt": b"keep this file"}
        if preferences is not None:
            self.private_files[update.PREFERENCES_FILE] = preferences
        self.overlay_mode = overlay_mode
        self.uid_mode = uid_mode
        self.emulator = emulator
        self.stopwatch_running = stopwatch_running
        self.middor_installed = middor_installed
        self.overlay_changes = []
        self.projection = update.PACKAGE
        self.log = "Preview frame ready after 200ms\nPreview visible=true type=2038"
        self.stopped = False
        self.cleaned = False
        self.installs = []

    def launch(self, *args):
        self.scene = "clock" if self.clock in args else "landing"

    @property
    def preferences(self):
        return self.private_files.get(update.PREFERENCES_FILE)

    def current_user(self):
        return "0"

    def run_as(self, *args, input_data=None):
        cmd = args[0]
        files = self.private_files
        dirs = self.private_dirs
        if cmd == "sh" and args[1] == "-c":
            words = shlex.split(args[2])
            if words[:3] == ["if", "[", "-e"]:
                return b"yes" if words[3] in files or words[3] in dirs else b"no"
            if words[:2] == ["cat", ">"] and input_data is not None:
                files[words[2]] = input_data
                return b""
        if cmd == "mkdir":
            path = args[-1]
            if path in dirs and "-p" not in args:
                raise update.CaptureError("Directory already exists")
            dirs.add(path)
        elif cmd == "touch":
            files.setdefault(args[1], b"")
        elif cmd == "cat":
            if args[1] not in files:
                raise update.CaptureError("File does not exist")
            return files[args[1]]
        elif cmd == "mv":
            source, destination = args[-2:]
            if source not in files:
                raise update.CaptureError("Source does not exist")
            if self.scene != "stopped":
                raise AssertionError("Middor must be stopped before replacing preferences")
            files[destination] = files.pop(source)
        elif cmd == "rm" and args[1] == "-f":
            for name in args[2:]:
                files.pop(name, None)
        elif cmd == "rmdir":
            if any(name.startswith(args[1] + "/") for name in files):
                raise update.CaptureError("Backup directory is not empty")
            dirs.remove(args[1])
        else:
            raise AssertionError(f"Unexpected private file operation: {args}")
        return b""

    def shell(self, *args):
        if args == ("getprop", "ro.build.version.sdk"):
            return "36"
        if args == ("getprop", "sys.boot_completed"):
            return "1"
        if args == ("pm", "list", "packages"):
            return f"package:{self.clock}"
        if args == ("pm", "list", "packages", "--user", "0", update.PACKAGE):
            return f"package:{update.PACKAGE}" if self.middor_installed else ""
        if args == ("pidof", update.PACKAGE):
            return "1234"
        if args == ("dumpsys", "media_projection"):
            return self.projection
        if args == ("dumpsys", "activity", "activities"):
            return f"topResumedActivity=ActivityRecord{{ u0 {self.clock}/.DeskClock}}"
        if args == ("appops", "get", "--user", "0", update.PACKAGE, update.OVERLAY_OP):
            uid = f"Uid mode: {update.OVERLAY_OP}: {self.uid_mode}\n" if self.uid_mode else ""
            mode = (f"{update.OVERLAY_OP}: {self.overlay_mode}; time=+1s"
                    if self.overlay_mode else "No operations.\nDefault mode: default")
            return uid + mode
        if args[:2] == ("appops", "set"):
            if args[2:-1] != ("--user", "0", update.PACKAGE, update.OVERLAY_OP):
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
            self.middor_installed = True
            return b"Success"
        if args[:1] == ("logcat",):
            return self.log.encode()
        if args == ("exec-out", "screencap", "-p"):
            scene = self.scene
            if scene == "consent":
                scene += ":single" if self.single_app else ":entire"
            self.captures.append(scene)
            self.capture_settings.append((self.preferences, self.overlay_mode))
            data = make_png(colour=len(self.captures))
            self.images.append(data)
            return data
        raise AssertionError(f"Unexpected ADB call: {args}")

    def read_ui(self):
        root = ET.Element("hierarchy")
        if self.scene == "clock":
            root.append(element(self.clock, description="Stopwatch"))
            if self.stopwatch_running:
                root.append(element(self.clock, description="Pause"))
        elif self.scene == "landing":
            root.extend([
                element(update.PACKAGE, update.START_BUTTON),
                element(update.PACKAGE, description="Settings"),
                element(update.PACKAGE, description="Help"),
            ])
        elif self.scene == "settings":
            # Settings controls can be offscreen or merged by Compose. No switch lookup is needed.
            root.extend([
                element(update.PACKAGE, "Permissions"),
                element(update.PACKAGE, "App Info"),
            ])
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
            if label == "Pause" and self.stopwatch_running:
                self.stopwatch_running = False
            else:
                self.assert_label(label, "Stopwatch")
        elif self.scene == "landing":
            if label == update.START_BUTTON and (
                self.preferences != CAPTURE_PROFILE
                or (self.overlay_mode != "allow" and self.uid_mode != "allow")
            ):
                raise AssertionError("Mirroring needs the capture profile and overlay permission")
            self.scene = {
                "Settings": "settings", "Help": "help", update.START_BUTTON: "consent",
            }[label]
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

    def assert_preferences_restored(self, device):
        self.assertEqual(device.preferences, device.original_preferences)
        self.assertEqual(device.private_files["files/unrelated.txt"], b"keep this file")
        self.assertNotIn(update.BACKUP_DIR, device.private_dirs)
        self.assertFalse(any(name.startswith(update.BACKUP_DIR + "/") for name in device.private_files))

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

    def test_private_binary_write_uses_current_user_and_raw_adb_shell(self):
        results = [b"10\n", b"", b"10\n", CAPTURE_PROFILE]
        with patch.object(update.subprocess, "run", side_effect=[
            subprocess.CompletedProcess([], 0, stdout=result, stderr=b"") for result in results
        ]) as run:
            device = update.Device("adb", "emulator-5554")
            device.run_as("sh", "-c", "cat > 'file with spaces'", input_data=CAPTURE_PROFILE)
            self.assertEqual(device.run_as("cat", "file with spaces"), CAPTURE_PROFILE)
        user_command = [
            "adb", "-s", "emulator-5554", "shell", "am", "get-current-user",
        ]
        self.assertEqual(run.call_args_list[0].args[0], user_command)
        self.assertEqual(run.call_args_list[2].args[0], user_command)
        for actual, expected in zip(run.call_args_list[1::2], (
            ["sh", "-c", "cat > 'file with spaces'"], ["cat", "file with spaces"],
        )):
            command = actual.args[0]
            self.assertEqual(command[:-1], ["adb", "-s", "emulator-5554", "shell", "-T", "-e", "none"])
            self.assertEqual(shlex.split(command[-1]), ["run-as", update.PACKAGE, "--user", "10", *expected])
        self.assertEqual(run.call_args_list[1].kwargs["input"], CAPTURE_PROFILE)
        self.assertNotIn("input", run.call_args_list[3].kwargs)

    def test_private_writes_and_force_stop_refuse_a_changed_android_user(self):
        device = update.Device("adb", "emulator-5554")
        with patch.object(device, "shell", side_effect=["10", "11", "11"]) as shell:
            self.assertEqual(device.current_user(), "10")
            with patch.object(device, "run") as run:
                with self.assertRaisesRegex(update.CaptureError, "Android user changed"):
                    device.run_as("rm", "-f", update.PREFERENCES_FILE)
                run.assert_not_called()
            with self.assertRaisesRegex(update.CaptureError, "Android user changed"):
                device.stop_middor()
        self.assertEqual(shell.call_count, 3)
        self.assertTrue(all(call.args == ("am", "get-current-user") for call in shell.call_args_list))

    def test_capture_profile_matches_androidx_preference_map(self):
        self.assertEqual(update.encode_preferences(update.CAPTURE_PREFERENCES), CAPTURE_PROFILE)
        self.assertEqual(update.protobuf_varint(128), b"\x80\x01")
        self.assertEqual(update.encode_preferences({}), b"")
        with self.assertRaises(ValueError):
            update.encode_preferences({"negative": -1})
        with self.assertRaises(TypeError):
            update.encode_preferences({"unsupported": []})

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
                self.assert_preferences_restored(device)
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

    def test_automatic_capture_prepares_arbitrary_preferences_or_a_fresh_install(self):
        for preferences, overlay, emulator, uid, expected_overlay_changes in (
            (None, None, True, None, ["allow", "default"]),
            (ORIGINAL_PREFERENCES, "ignore", True, None, ["allow", "ignore"]),
            (b"", "deny", True, None, ["allow", "deny"]),
            (ORIGINAL_PREFERENCES, "allow", False, None, []),
            (ORIGINAL_PREFERENCES, "default", True, "allow", []),
        ):
            with self.subTest(preferences=preferences, overlay=overlay, emulator=emulator, uid=uid):
                device = FakeDevice(preferences=preferences, overlay_mode=overlay, emulator=emulator,
                                    uid_mode=uid, stopwatch_running=True)
                screenshots = update.ScreenshotSet(device, self.staging)
                update.automatic_capture(device, screenshots)
                self.assertEqual(device.captures, [
                    "landing", "settings", "help", "consent:single", "picker", "mirror",
                ])
                self.assertEqual([prefs for prefs, _ in device.capture_settings], [CAPTURE_PROFILE] * 6)
                self.assertTrue(all(op == "allow" or uid == "allow" for _, op in device.capture_settings))
                self.assertFalse(device.stopwatch_running)
                self.assert_preferences_restored(device)
                self.assertEqual(device.overlay_mode, (overlay or "default"))
                self.assertEqual(device.uid_mode, uid)
                self.assertEqual(device.overlay_changes, expected_overlay_changes)
                self.assert_originals_unchanged()

    def test_no_automatic_permission_grant_on_a_physical_phone_or_restricted_uid(self):
        for emulator, uid, message in (
            (False, None, "Grant Middor's Overlay permission"),
            (True, "ignore", "UID-level overlay restriction"),
        ):
            with self.subTest(emulator=emulator, uid=uid):
                device = FakeDevice(overlay_mode="default", emulator=emulator, uid_mode=uid)
                screenshots = update.ScreenshotSet(device, self.staging)
                with self.assertRaisesRegex(update.CaptureError, message):
                    update.automatic_capture(device, screenshots)
                self.assertEqual(device.captures, [])
                self.assert_preferences_restored(device)
                self.assertEqual(device.overlay_changes, [])
                self.assert_originals_unchanged()

    def test_failed_profile_install_still_restores_original_settings(self):
        device = FakeDevice(overlay_mode="ignore")
        screenshots = update.ScreenshotSet(device, self.staging)
        write = update.write_private_file

        def fail_after_install(device, temporary, destination, data):
            write(device, temporary, destination, data)
            if destination == update.PREFERENCES_FILE:
                raise update.CaptureError("profile installation failed")

        with patch.object(update, "write_private_file", side_effect=fail_after_install):
            with self.assertRaisesRegex(update.CaptureError, "profile installation failed"):
                update.automatic_capture(device, screenshots)
        self.assert_preferences_restored(device)
        self.assertEqual(device.overlay_changes, [])
        self.assert_originals_unchanged()

    def test_corrupt_profile_transfer_restores_backup_without_granting_permission(self):
        device = FakeDevice(overlay_mode="ignore")
        screenshots = update.ScreenshotSet(device, self.staging)
        private = device.run_as

        def corrupt_readback(*args, **kwargs):
            if args == ("cat", update.PROFILE_TEMP):
                return b"truncated data"
            return private(*args, **kwargs)

        with patch.object(device, "run_as", side_effect=corrupt_readback):
            with self.assertRaisesRegex(update.CaptureError, "Could not verify the temporary file"):
                update.automatic_capture(device, screenshots)
        self.assert_preferences_restored(device)
        self.assertEqual(device.overlay_changes, [])
        self.assert_originals_unchanged()

    def test_failed_permission_grant_restores_appop_and_preferences(self):
        device = FakeDevice(overlay_mode="deny")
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
        self.assert_preferences_restored(device)
        self.assertEqual(device.overlay_mode, "deny")
        self.assertEqual(device.overlay_changes, ["allow", "deny"])
        self.assertTrue(device.stopped)
        self.assert_originals_unchanged()

    def test_interrupt_during_mirror_restores_original_settings(self):
        device = FakeDevice(overlay_mode="default")
        screenshots = update.ScreenshotSet(device, self.staging)
        with patch.object(update, "wait_for_mirror", side_effect=KeyboardInterrupt):
            with self.assertRaises(KeyboardInterrupt):
                update.automatic_capture(device, screenshots)
        self.assert_preferences_restored(device)
        self.assertEqual(device.overlay_mode, "default")
        self.assertTrue(device.stopped)
        self.assert_originals_unchanged()

    def test_failed_preferences_restoration_keeps_backup_and_restores_permission(self):
        device = FakeDevice(overlay_mode="default")
        screenshots = update.ScreenshotSet(device, self.staging)
        private = device.run_as

        def fail_restoring(*args, **kwargs):
            if args == ("mv", "-f", update.BACKUP_FILE, update.PREFERENCES_FILE):
                raise update.CaptureError("Backup unavailable")
            return private(*args, **kwargs)

        with patch.object(device, "run_as", side_effect=fail_restoring):
            with self.assertRaisesRegex(update.CaptureError, "Could not restore capture device settings"):
                update.automatic_capture(device, screenshots)
        self.assertEqual(device.captures[-1], "mirror")
        self.assertEqual(device.overlay_changes, ["allow", "default"])
        self.assertEqual(device.overlay_mode, "default")
        self.assertEqual(device.private_files[update.BACKUP_FILE], ORIGINAL_PREFERENCES)
        self.assert_originals_unchanged()
        self.assertTrue(update.restore_capture_setup(device))
        self.assert_preferences_restored(device)

    def test_failed_permission_restoration_keeps_mode_and_restores_preferences(self):
        device = FakeDevice(overlay_mode="ignore")
        screenshots = update.ScreenshotSet(device, self.staging)
        set_appop = update.set_overlay_appop

        def fail_restoring(device, mode):
            if mode == "ignore":
                raise update.CaptureError("Permission unavailable")
            return set_appop(device, mode)

        with patch.object(update, "set_overlay_appop", side_effect=fail_restoring):
            with self.assertRaisesRegex(update.CaptureError, "Could not restore capture device settings"):
                update.automatic_capture(device, screenshots)
        self.assertEqual(device.preferences, ORIGINAL_PREFERENCES)
        self.assertEqual(device.private_files[update.BACKUP_APP_OP], b"ignore")
        self.assert_originals_unchanged()
        self.assertTrue(update.restore_capture_setup(device))
        self.assertEqual(device.overlay_mode, "ignore")
        self.assert_preferences_restored(device)

    def test_unfinished_capture_is_not_overwritten_and_can_be_recovered(self):
        device = FakeDevice(overlay_mode="allow")
        device.private_dirs.add(update.BACKUP_DIR)
        device.private_files[update.BACKUP_FILE] = device.private_files[update.PREFERENCES_FILE]
        device.private_files[update.PREFERENCES_FILE] = CAPTURE_PROFILE
        device.private_files[update.BACKUP_APP_OP] = b"default"
        screenshots = update.ScreenshotSet(device, self.staging)
        with self.assertRaisesRegex(update.CaptureError, "unfinished Middor screenshot backup"):
            update.automatic_capture(device, screenshots)
        self.assertEqual(device.private_files[update.BACKUP_FILE], ORIGINAL_PREFERENCES)
        self.assertEqual(device.preferences, CAPTURE_PROFILE)
        self.assertEqual(device.overlay_changes, [])
        self.assertFalse(device.stopped)
        self.assertFalse(device.cleaned)
        self.assertTrue(update.restore_capture_setup(device))
        self.assertEqual(device.overlay_mode, "default")
        self.assert_preferences_restored(device)
        self.assertFalse(update.restore_capture_setup(device))
        self.assert_originals_unchanged()

    @unittest.skipUnless(update.os.name == "posix", "Requires POSIX shell utilities")
    def test_profile_backup_and_restore_with_real_files_and_shell_commands(self):
        for index, original in enumerate((None, b"", ORIGINAL_PREFERENCES)):
            with self.subTest(original=original):
                device = FakeDevice(overlay_mode="ignore")
                app_dir = self.root / f"app data {index}"
                prefs = app_dir / update.PREFERENCES_FILE
                prefs.parent.mkdir(parents=True)
                if original is not None:
                    prefs.write_bytes(original)
                unrelated = app_dir / "files/unrelated.txt"
                unrelated.write_bytes(b"preserve")

                def local_run_as(*args, input_data=None):
                    result = subprocess.run(
                        args, cwd=app_dir, input=input_data, capture_output=True, check=False
                    )
                    if result.returncode:
                        raise update.CaptureError(result.stderr.decode())
                    return result.stdout

                with patch.object(device, "run_as", side_effect=local_run_as):
                    with self.assertRaisesRegex(update.CaptureError, "capture failed"):
                        with update.capture_setup(device):
                            self.assertEqual(prefs.read_bytes(), CAPTURE_PROFILE)
                            if original is None:
                                self.assertTrue((app_dir / update.BACKUP_ABSENT).is_file())
                            else:
                                self.assertEqual((app_dir / update.BACKUP_FILE).read_bytes(), original)
                            raise update.CaptureError("capture failed")
                self.assertEqual(prefs.read_bytes() if prefs.exists() else None, original)
                self.assertFalse((app_dir / update.BACKUP_DIR).exists())
                self.assertEqual(unrelated.read_bytes(), b"preserve")
                self.assertEqual(device.overlay_mode, "ignore")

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
            device = FakeDevice(overlay_mode="default")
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
                self.assert_preferences_restored(device)
                self.assertEqual(device.overlay_mode, "default")
                self.assertFalse(list(self.root.glob(".middor-screenshots-*")))

    def test_capture_rejects_unfinished_backup_in_both_modes(self):
        for flags in ([], ["--guided"]):
            for stage in ("before_build", "during_build", "during_install"):
                with self.subTest(flags=flags, stage=stage):
                    device = FakeDevice(overlay_mode="allow")

                    def pending_backup():
                        device.private_dirs.add(update.BACKUP_DIR)
                        device.private_files[update.BACKUP_FILE] = ORIGINAL_PREFERENCES
                        device.private_files[update.PREFERENCES_FILE] = CAPTURE_PROFILE
                        device.private_files[update.BACKUP_APP_OP] = b"default"

                    def build_apk(*args, **kwargs):
                        if stage == "during_build":
                            pending_backup()

                    run_adb_command = device.run

                    def run(*args, **kwargs):
                        result = run_adb_command(*args, **kwargs)
                        if args[:1] == ("install",) and stage == "during_install":
                            pending_backup()
                        return result

                    if stage == "before_build":
                        pending_backup()

                    with (
                        patch.object(update.sys, "argv", ["update-screenshots.py", *flags]),
                        patch.object(update, "adb_path", return_value="adb"),
                        patch.object(update, "run_adb", return_value=b"List of devices attached\nemulator-5554\tdevice\n"),
                        patch.object(update, "Device", return_value=device),
                        patch.object(update.subprocess, "run", side_effect=build_apk) as build,
                        patch.object(device, "run", side_effect=run),
                        patch.object(update, "ROOT", self.root),
                        patch.object(update, "OUTPUT", self.output),
                        patch.object(update, "APK", self.root / "app-debug.apk"),
                    ):
                        self.assertEqual(update.main(), 1)
                        self.assertEqual(build.call_count, int(stage != "before_build"))
                    self.assertEqual(len(device.installs), int(stage == "during_install"))
                    self.assertFalse(device.stopped)
                    self.assertFalse(device.cleaned)
                    self.assertEqual(device.captures, [])
                    self.assertEqual(device.private_files[update.BACKUP_FILE], ORIGINAL_PREFERENCES)
                    self.assertEqual(device.private_files[update.BACKUP_APP_OP], b"default")
                    self.assertEqual(device.preferences, CAPTURE_PROFILE)
                    self.assertEqual(device.overlay_changes, [])
                    self.assert_originals_unchanged()

    def test_guided_capture_cannot_open_middor_with_an_unfinished_backup(self):
        device = FakeDevice(overlay_mode="allow")
        device.private_dirs.add(update.BACKUP_DIR)
        screenshots = update.ScreenshotSet(device, self.staging)
        with self.assertRaisesRegex(update.CaptureError, "unfinished Middor screenshot backup"):
            update.guided_capture(device, screenshots)
        self.assertIsNone(device.scene)
        self.assertFalse(device.stopped)
        self.assertFalse(device.cleaned)
        self.assertEqual(device.captures, [])

    def test_main_can_install_middor_when_no_app_data_exists_yet(self):
        device = FakeDevice(preferences=None, overlay_mode="default", middor_installed=False)
        run_as = device.run_as

        def run_as_installed(*args, **kwargs):
            self.assertTrue(device.middor_installed, "run-as must wait until Middor is installed")
            return run_as(*args, **kwargs)

        with (
            patch.object(update.sys, "argv", ["update-screenshots.py"]),
            patch.object(update, "adb_path", return_value="adb"),
            patch.object(update, "run_adb", return_value=b"List of devices attached\nemulator-5554\tdevice\n"),
            patch.object(update, "Device", return_value=device),
            patch.object(device, "run_as", side_effect=run_as_installed),
            patch.object(update.subprocess, "run") as build,
            patch.object(update, "ROOT", self.root),
            patch.object(update, "OUTPUT", self.output),
            patch.object(update, "APK", self.root / "app-debug.apk"),
        ):
            self.assertEqual(update.main(), 0)
            build.assert_called_once()
        self.assertTrue(device.middor_installed)
        self.assertEqual(len(device.installs), 1)
        self.assertEqual(len(device.captures), len(update.SCREENSHOTS))
        self.assertTrue(device.cleaned)
        self.assert_preferences_restored(device)

    def test_restore_only_never_builds_installs_or_captures(self):
        device = FakeDevice(preferences=None, overlay_mode="allow")
        device.private_dirs.add(update.BACKUP_DIR)
        device.private_files[update.BACKUP_ABSENT] = b""
        device.private_files[update.BACKUP_APP_OP] = b"ignore"
        device.private_files[update.PREFERENCES_FILE] = CAPTURE_PROFILE
        with (
            patch.object(update.sys, "argv", ["update-screenshots.py", "--restore-only"]),
            patch.object(update, "adb_path", return_value="adb"),
            patch.object(update, "run_adb", return_value=b"List of devices attached\nemulator-5554\tdevice\n"),
            patch.object(update, "Device", return_value=device),
            patch.object(update.subprocess, "run") as build,
        ):
            self.assertEqual(update.main(), 0)
            build.assert_not_called()
        self.assert_preferences_restored(device)
        self.assertEqual(device.overlay_mode, "ignore")
        self.assertEqual(device.installs, [])
        self.assertEqual(device.captures, [])


if __name__ == "__main__":
    unittest.main()
