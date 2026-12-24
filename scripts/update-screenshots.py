#!/usr/bin/env python3
"""Capture the store and README screenshots from a real Android display."""

import argparse
from contextlib import contextmanager
import os
from pathlib import Path
import re
import shlex
import shutil
import struct
import subprocess
import sys
import tempfile
import time
import xml.etree.ElementTree as ET
import zlib

ROOT = Path(__file__).resolve().parents[1]
PACKAGE = "org.nktnet.middor"
MAIN_ACTIVITY = f"{PACKAGE}/.MainActivity"
SYSTEM_UI = "com.android.systemui"
CLOCK_PACKAGES = ("com.google.android.deskclock", "com.android.deskclock")
APK = ROOT / "app/build/outputs/apk/debug/app-debug.apk"
OUTPUT = ROOT / "metadata/en-US/images/phoneScreenshots"

LANDING = "001.landing-screen.png"
CONSENT = "002.landing-screen-start.png"
PICKER = "003.landing-screen-app-selection.png"
MIRROR = "004.clock-app-flipped.png"
SETTINGS = "005.settings-screen.png"
HELP = "006.help-screen.png"
SCREENSHOTS = (LANDING, CONSENT, PICKER, MIRROR, SETTINGS, HELP)
START_BUTTON = "Start Mirror Display Overlay"
OVERLAY_OP = "SYSTEM_ALERT_WINDOW"
APP_OP_MODES = {"allow", "ignore", "deny", "default", "foreground"}
PREFERENCES_DIR = "files/datastore"
PREFERENCES_FILE = f"{PREFERENCES_DIR}/user_settings.preferences_pb"
BACKUP_DIR = f"{PREFERENCES_DIR}/.middor-screenshot-backup"
BACKUP_FILE = f"{BACKUP_DIR}/original.preferences_pb"
BACKUP_ABSENT = f"{BACKUP_DIR}/original-absent"
BACKUP_APP_OP = f"{BACKUP_DIR}/overlay-mode"
PROFILE_TEMP = f"{BACKUP_DIR}/profile.tmp"
APP_OP_TEMP = f"{BACKUP_DIR}/overlay-mode.tmp"
# Matches the keys and types in UserSettings. Use one capture profile for every image.
CAPTURE_PREFERENCES = {
    "user_settings.theme_option": "DARK",
    "user_settings.start_on_launch": False,
    "user_settings.keep_screen_on": False,
    "user_settings.flip_horizontally": True,
    "user_settings.upside_down": False,
    "user_settings.remove_system_bars": False,
    "user_settings.start_delay_seconds": 0,
    "user_settings.touch_mode": "BLOCKED",
    "user_settings.touch_feedback": False,
    "user_settings.close_button_position": "DRAGGABLE",
    "user_settings.close_button_x": 1.0,
    "user_settings.close_button_y": 0.0,
    "user_settings.tap_duration": 40,
}
# SystemUI changed its English sharing labels across Android versions.
SINGLE_APP = ("A single app", "Share one app")
ENTIRE_SCREEN = ("Entire screen", "Share entire screen")
CONTINUE = ("Start", "Continue", "Next", "Start now")
PICKER_TITLES = ("Share or record an app", "Choose app to share")
PNG_SIGNATURE = b"\x89PNG\r\n\x1a\n"


class CaptureError(Exception):
    pass


def adb_path():
    executable = shutil.which("adb")
    if executable:
        return executable
    for variable in ("ANDROID_HOME", "ANDROID_SDK_ROOT"):
        sdk = os.environ.get(variable)
        if sdk:
            candidate = Path(sdk) / "platform-tools" / ("adb.exe" if os.name == "nt" else "adb")
            if candidate.is_file():
                return str(candidate)
    raise CaptureError("ADB not found. Install Android SDK Platform-Tools or add adb to PATH.")


def run_adb(executable, *args, timeout=30, input_data=None):
    options = {} if input_data is None else {"input": input_data}
    result = subprocess.run(
        [executable, *args], capture_output=True, timeout=timeout, check=False, **options
    )
    if result.returncode:
        details = (result.stderr or result.stdout).decode(errors="replace").strip()
        raise CaptureError(f"ADB {' '.join(args)} failed: {details}")
    return result.stdout


def select_serial(listing, requested):
    devices = {}
    for line in listing.splitlines():
        if line.startswith(("List of devices", "*")):
            continue
        fields = line.split()
        if len(fields) >= 2:
            devices[fields[0]] = fields[1]
    if not requested:
        if len(devices) != 1:
            raise CaptureError("Connect one test device or specify --serial (see adb devices).")
        requested = next(iter(devices))
    if devices.get(requested) != "device":
        raise CaptureError(f"Device {requested} is not online and authorised (see adb devices).")
    return requested


class Device:
    def __init__(self, executable, serial):
        self.executable = executable
        self.serial = serial
        self.user_id = None
        self.ui_path = f"/data/local/tmp/middor-screenshots-{os.getpid()}.xml"

    def run(self, *args, timeout=30, input_data=None):
        return run_adb(self.executable, "-s", self.serial, *args, timeout=timeout, input_data=input_data)

    def shell(self, *args):
        return self.run("shell", *args).decode(errors="replace").strip()

    def current_user(self):
        user_id = self.shell("am", "get-current-user")
        if not user_id.isdigit():
            raise CaptureError("Could not identify the current Android user.")
        if self.user_id is not None and user_id != self.user_id:
            raise CaptureError(
                "The Android user changed during capture. Switch back to the original user before retrying."
            )
        self.user_id = user_id
        return user_id

    def run_as(self, *args, input_data=None):
        # Quote for Android's remote shell, not the host shell. Disable the PTY for binary data.
        command = shlex.join(("run-as", PACKAGE, "--user", self.current_user(), *args))
        return self.run("shell", "-T", "-e", "none", command, input_data=input_data)

    def launch(self, *args):
        output = self.shell("am", "start", "-W", "--user", self.current_user(), *args)
        if "Status: ok" not in output:
            raise CaptureError(f"Could not launch activity: {output}")

    def stop_middor(self):
        self.shell("am", "force-stop", "--user", self.current_user(), PACKAGE)

    def is_emulator(self):
        return self.serial.startswith("emulator-") or any(
            self.shell("getprop", name) == "1" for name in ("ro.boot.qemu", "ro.kernel.qemu")
        )

    def read_ui(self):
        # Remove any previous dump so a failed dump cannot return stale nodes.
        self.shell("rm", "-f", self.ui_path)
        self.shell("uiautomator", "dump", self.ui_path)
        return ET.fromstring(self.run("exec-out", "cat", self.ui_path))

    def tap(self, node):
        left, top, right, bottom = bounds(node)
        self.shell("input", "tap", str((left + right) // 2), str((top + bottom) // 2))

    def back(self):
        self.shell("input", "keyevent", "KEYCODE_BACK")

    def cleanup(self):
        # Force-stopping Middor also releases its MediaProjection and mirror windows.
        self.stop_middor()
        self.shell("rm", "-f", self.ui_path)


def bounds(node):
    match = re.fullmatch(r"\[(\d+),(\d+)\]\[(\d+),(\d+)\]", node.get("bounds", ""))
    if match:
        left, top, right, bottom = map(int, match.groups())
        if left < right and top < bottom:
            return left, top, right, bottom
    return None


def find_node(tree, package, *labels):
    wanted = {label.casefold() for label in labels}
    for node in tree.iter("node"):
        if node.get("package") != package or node.get("enabled") == "false" or not bounds(node):
            continue
        if any(node.get(key, "").strip().casefold() in wanted for key in ("text", "content-desc")):
            return node
    return None


def wait_for_ui(device, package, *labels, timeout=30, predicate=None):
    deadline = time.monotonic() + timeout
    last_error = None
    while True:
        try:
            tree = device.read_ui()
            if find_node(tree, package, *labels) is not None and (
                predicate is None or predicate(tree)
            ):
                return tree
            last_error = None
        except (CaptureError, ET.ParseError, subprocess.TimeoutExpired) as error:
            # The window may be changing while UI Automator dumps the hierarchy.
            last_error = error
        if time.monotonic() >= deadline:
            message = f"Could not find {' / '.join(labels)} in {package}. Try --guided."
            if last_error is not None:
                message += f" Last UI dump error: {last_error}"
            raise CaptureError(message)
        time.sleep(0.5)


def click(device, package, *labels):
    tree = wait_for_ui(device, package, *labels)
    device.tap(find_node(tree, package, *labels))


def protobuf_varint(value):
    if value < 0:
        raise ValueError("The capture profile only uses nonnegative integers.")
    data = bytearray()
    while value >= 128:
        data.append((value & 127) | 128)
        value >>= 7
    data.append(value)
    return bytes(data)


def protobuf_bytes(field, value):
    return protobuf_varint((field << 3) | 2) + protobuf_varint(len(value)) + value


def encode_preferences(preferences):
    """Encode AndroidX DataStore's PreferenceMap without a host protobuf dependency."""
    # PreferenceMap.preferences is map<string, Value> at field 1.
    # Value's oneof tags are boolean=1, float=2, integer=3 and string=5.
    entries = []
    for key, value in preferences.items():
        if isinstance(value, bool):
            encoded = b"\x08" + protobuf_varint(int(value))
        elif isinstance(value, float):
            encoded = b"\x15" + struct.pack("<f", value)
        elif isinstance(value, int):
            encoded = b"\x18" + protobuf_varint(value)
        elif isinstance(value, str):
            encoded = protobuf_bytes(5, value.encode())
        else:
            raise TypeError(f"Unsupported capture preference type: {type(value).__name__}")
        entry = protobuf_bytes(1, key.encode()) + protobuf_bytes(2, encoded)
        entries.append(protobuf_bytes(1, entry))
    return b"".join(entries)


def private_exists(device, path):
    # Keep an inaccessible app directory distinct from a missing file.
    result = device.run_as(
        "sh", "-c", f"if [ -e {shlex.quote(path)} ]; then printf yes; else printf no; fi"
    )
    if result not in (b"yes", b"no"):
        raise CaptureError(f"Could not check Middor's private path {path}.")
    return result == b"yes"


def require_no_capture_backup(device):
    if private_exists(device, BACKUP_DIR):
        raise CaptureError(
            "An unfinished Middor screenshot backup exists. Use --restore-only when no capture is running."
        )


def check_installed_capture_backup(device):
    # Reinstalling an installed APK can stop the app. Check before building or
    # installing so an interrupted or still-running capture is not disturbed.
    packages = device.shell("pm", "list", "packages", "--user", device.current_user(), PACKAGE)
    if f"package:{PACKAGE}" in packages.splitlines():
        require_no_capture_backup(device)


def write_private_file(device, temporary, destination, data):
    device.run_as("sh", "-c", f"cat > {shlex.quote(temporary)}", input_data=data)
    # Read back the raw bytes before making the new file visible to DataStore.
    if device.run_as("cat", temporary) != data:
        raise CaptureError(f"Could not verify the temporary file {temporary}.")
    device.run_as("mv", "-f", temporary, destination)


def parse_overlay_appop(output):
    package = re.search(r"^\s*SYSTEM_ALERT_WINDOW:\s*(\w+)", output, re.MULTILINE)
    uid = re.search(r"^\s*Uid mode:\s*SYSTEM_ALERT_WINDOW:\s*(\w+)", output, re.MULTILINE)
    default = re.search(r"^\s*Default mode:\s*(\w+)", output, re.MULTILINE)
    if package:
        mode = package.group(1)
    elif default:
        mode = default.group(1)
    elif "No operations." in output.splitlines() or uid:
        mode = "default"
    else:
        raise CaptureError("Could not read Middor's overlay permission from appops. Try --guided.")
    uid_mode = uid.group(1) if uid else None
    if mode not in APP_OP_MODES or (uid_mode is not None and uid_mode not in APP_OP_MODES):
        raise CaptureError("Unrecognised overlay permission mode. Try --guided.")
    return mode, uid_mode


def overlay_appop(device):
    return parse_overlay_appop(
        device.shell("appops", "get", "--user", device.current_user(), PACKAGE, OVERLAY_OP)
    )


def set_overlay_appop(device, mode):
    # Change only Middor's package app-op, not the UID or any other permission.
    device.shell("appops", "set", "--user", device.current_user(), PACKAGE, OVERLAY_OP, mode)
    package_mode, uid_mode = overlay_appop(device)
    if package_mode != mode:
        raise CaptureError(f"Could not set Middor's overlay permission to {mode}.")
    return package_mode, uid_mode


def restore_capture_setup(device):
    """Restore the on-device backup, even after the host script has exited."""
    if not private_exists(device, BACKUP_DIR):
        return False
    # DataStore must not have a running writer when the original file is restored.
    device.stop_middor()
    errors = []

    def attempt(description, restore):
        try:
            restore()
        except (CaptureError, OSError, subprocess.SubprocessError) as error:
            errors.append(f"{description}: {error}")

    def restore_preferences():
        existed = private_exists(device, BACKUP_FILE)
        absent = private_exists(device, BACKUP_ABSENT)
        if existed and absent:
            raise CaptureError("The original preferences backup is ambiguous.")
        if existed:
            device.run_as("mv", "-f", BACKUP_FILE, PREFERENCES_FILE)
        elif absent:
            device.run_as("rm", "-f", PREFERENCES_FILE)
            device.run_as("rm", "-f", BACKUP_ABSENT)
        # No marker means backup creation failed before changing the original, or it was restored.

    def restore_permission():
        if private_exists(device, BACKUP_APP_OP):
            mode = device.run_as("cat", BACKUP_APP_OP).decode(errors="replace")
            if mode not in APP_OP_MODES:
                raise CaptureError("The saved overlay permission mode is invalid.")
            set_overlay_appop(device, mode)
            device.run_as("rm", "-f", BACKUP_APP_OP)

    attempt("restore original preferences", restore_preferences)
    attempt("restore overlay permission", restore_permission)
    if errors:
        raise CaptureError("Could not restore capture device settings. " + ". ".join(errors))

    device.run_as("rm", "-f", PROFILE_TEMP, APP_OP_TEMP)
    device.run_as("rmdir", BACKUP_DIR)
    print("Restored the original Middor preferences and overlay permission", flush=True)
    return True


@contextmanager
def capture_setup(device):
    """Install a known screenshot profile while keeping the original preferences on the device."""
    require_no_capture_backup(device)
    original_op, uid_mode = overlay_appop(device)
    if uid_mode not in (None, "default", "allow"):
        raise CaptureError("Middor has a UID-level overlay restriction. Grant Overlay or use --guided.")
    needs_overlay = original_op != "allow" and uid_mode != "allow"
    if needs_overlay and not device.is_emulator():
        raise CaptureError(
            "Grant Middor's Overlay permission on the test phone, or use --guided. "
            "Automatic temporary permission grants are limited to emulators."
        )

    # Reserve a backup directory before moving any user data. Never overwrite another capture's backup.
    device.run_as("mkdir", "-p", PREFERENCES_DIR)
    require_no_capture_backup(device)
    device.run_as("mkdir", BACKUP_DIR)
    capture_failed = False
    try:
        device.stop_middor()
        if private_exists(device, PREFERENCES_FILE):
            # An atomic move preserves the original file, including unknown and legacy preferences.
            device.run_as("mv", PREFERENCES_FILE, BACKUP_FILE)
        else:
            device.run_as("touch", BACKUP_ABSENT)
        print("Preparing Middor's temporary screenshot preferences", flush=True)
        write_private_file(device, PROFILE_TEMP, PREFERENCES_FILE, encode_preferences(CAPTURE_PREFERENCES))
        if needs_overlay:
            # Persist the previous mode before granting permission, so a disconnected device is recoverable.
            write_private_file(device, APP_OP_TEMP, BACKUP_APP_OP, original_op.encode())
            print("Temporarily granting Middor the overlay permission", flush=True)
            _, new_uid_mode = set_overlay_appop(device, "allow")
            if new_uid_mode not in (None, "default", "allow"):
                raise CaptureError("A UID-level restriction still prevents the overlay.")
        yield
    except BaseException:
        capture_failed = True
        raise
    finally:
        try:
            if not restore_capture_setup(device):
                raise CaptureError("The screenshot preferences backup disappeared.")
        except (CaptureError, OSError, subprocess.SubprocessError) as error:
            message = f"{error} Reconnect the device and use --restore-only before capturing again."
            if capture_failed:
                print(f"Warning: {message}", file=sys.stderr)
            else:
                # Do not publish a new screenshot set if temporary setup could not be undone.
                raise CaptureError(message) from error


@contextmanager
def cleanup_after_capture(device):
    # Only enter this context after the capture has been allowed to start.
    try:
        yield
    finally:
        try:
            device.cleanup()
        except (CaptureError, OSError, subprocess.TimeoutExpired) as error:
            print(
                f"Warning: could not stop Middor or clean up the device: {error}", file=sys.stderr
            )


def png_size(data):
    """Validate the PNG chunk stream before using its portrait dimensions."""
    if not data.startswith(PNG_SIGNATURE):
        raise CaptureError("ADB did not return a PNG screenshot.")
    offset = len(PNG_SIGNATURE)
    size = None
    has_image_data = False
    while offset + 12 <= len(data):
        length, kind = struct.unpack_from(">I4s", data, offset)
        end = offset + 12 + length
        if end > len(data):
            break
        checksum = struct.unpack_from(">I", data, end - 4)[0]
        if zlib.crc32(data[offset + 4:end - 4]) != checksum:
            raise CaptureError("Screenshot PNG has an invalid checksum.")
        if size is None:
            if kind != b"IHDR" or length != 13:
                break
            size = struct.unpack_from(">II", data, offset + 8)
        elif kind == b"IDAT":
            has_image_data = True
        elif kind == b"IEND" and length == 0 and has_image_data and end == len(data):
            if 0 < size[0] < size[1]:
                return size
            raise CaptureError("Use a portrait phone display for screenshots.")
        offset = end
    raise CaptureError("Incomplete or invalid screenshot PNG.")


class ScreenshotSet:
    def __init__(self, device, staging):
        self.device = device
        self.staging = staging
        self.size = None

    def capture(self, name):
        # Give the last UI transition a moment to settle before reading the display.
        time.sleep(0.5)
        data = self.device.run("exec-out", "screencap", "-p")
        size = png_size(data)
        if self.size is not None and self.size != size:
            raise CaptureError("Display size changed during capture. Keep the device in portrait.")
        self.size = size
        (self.staging / name).write_bytes(data)
        print(f"Captured {name} ({size[0]} x {size[1]})", flush=True)

    def publish(self, destination):
        if any(not (self.staging / name).is_file() for name in SCREENSHOTS):
            raise CaptureError("Not all screenshots were captured.")
        for name in SCREENSHOTS:
            (self.staging / name).replace(destination / name)


def open_clock(device):
    installed = set(device.shell("pm", "list", "packages").splitlines())
    clocks = [package for package in CLOCK_PACKAGES if f"package:{package}" in installed]
    if len(clocks) != 1:
        raise CaptureError("Install one Android Clock app, or use --guided with your Clock app.")
    clock = clocks[0]
    device.launch(
        "-a", "android.intent.action.MAIN", "-c", "android.intent.category.LAUNCHER", "-p", clock
    )
    click(device, clock, "Stopwatch")
    # Pause a running demo stopwatch when the Clock app exposes its pause control.
    stopwatch = wait_for_ui(device, clock, "Stopwatch")
    pause = find_node(stopwatch, clock, "Pause", "Pause stopwatch", "Stop", "Stop stopwatch")
    if pause is not None:
        device.tap(pause)
        time.sleep(0.5)
    return clock


def single_app_dialog(device):
    tree = wait_for_ui(device, SYSTEM_UI, *SINGLE_APP, *ENTIRE_SCREEN)
    entire = find_node(tree, SYSTEM_UI, *ENTIRE_SCREEN)
    if entire is not None:
        single = find_node(tree, SYSTEM_UI, *SINGLE_APP)
        if single is None:
            device.tap(entire)
            tree = wait_for_ui(device, SYSTEM_UI, *SINGLE_APP)
            single = find_node(tree, SYSTEM_UI, *SINGLE_APP)
        device.tap(single)
    tree = wait_for_ui(device, SYSTEM_UI, *CONTINUE)
    if (
        find_node(tree, SYSTEM_UI, *SINGLE_APP) is None
        or find_node(tree, SYSTEM_UI, *ENTIRE_SCREEN) is not None
        or not any(
            "Middor" in node.get("text", "")
            for node in tree.iter("node")
            if node.get("package") == SYSTEM_UI
        )
    ):
        raise CaptureError("Middor's single-app sharing consent is not selected. Try --guided.")
    return tree


def wait_for_mirror(device, pid, clock, timeout=30):
    deadline = time.monotonic() + timeout
    while True:
        logs = device.run(
            "logcat", "-d", f"--pid={pid}", "-s",
            "MirrorCapture:D", "MirrorOverlay:D", "MirrorService:D"
        ).decode(errors="replace")
        states = [
            line for line in logs.splitlines()
            if any(message in line for message in (
                "Preview visible=", "Stopped mirror", "Unable to show mirror capture"
            ))
        ]
        if "Preview frame ready" in logs and states and "Preview visible=true" in states[-1]:
            # A ready frame alone does not prove the projection is still active on Clock.
            projection = device.shell("dumpsys", "media_projection")
            activities = device.shell("dumpsys", "activity", "activities")
            if PACKAGE in projection and any(
                f"{clock}/" in line
                for line in activities.splitlines()
                if "topResumedActivity" in line or "mResumedActivity" in line
            ):
                return
        if time.monotonic() >= deadline:
            raise CaptureError(
                "The mirror did not become visible on Clock. Check permissions or try --guided."
            )
        time.sleep(0.5)


def automatic_capture(device, screenshots):
    # Apply the same profile before launching Middor, not by locating individual Settings controls.
    with capture_setup(device), cleanup_after_capture(device):
        clock = open_clock(device)
        device.launch("-n", MAIN_ACTIVITY)
        wait_for_ui(device, PACKAGE, START_BUTTON)
        screenshots.capture(LANDING)

        click(device, PACKAGE, "Settings")
        wait_for_ui(device, PACKAGE, "App Info", "Permissions")
        screenshots.capture(SETTINGS)
        device.back()
        wait_for_ui(device, PACKAGE, START_BUTTON)

        click(device, PACKAGE, "Help")
        wait_for_ui(device, PACKAGE, "Instructions")
        screenshots.capture(HELP)
        device.back()
        wait_for_ui(device, PACKAGE, START_BUTTON)

        click(device, PACKAGE, START_BUTTON)
        dialog = single_app_dialog(device)
        screenshots.capture(CONSENT)
        device.tap(find_node(dialog, SYSTEM_UI, *CONTINUE))

        wait_for_ui(device, SYSTEM_UI, *PICKER_TITLES)
        picker = wait_for_ui(device, SYSTEM_UI, "Clock")
        screenshots.capture(PICKER)
        pid = device.shell("pidof", PACKAGE)
        if not pid.isdigit():
            raise CaptureError("Could not identify the running Middor process.")
        device.tap(find_node(picker, SYSTEM_UI, "Clock"))
        # Do not use UI Automator during the live MediaProjection session.
        # Wait for the current Middor process to show an actual captured frame.
        wait_for_mirror(device, pid, clock)
        screenshots.capture(MIRROR)


def guided_capture(device, screenshots):
    require_no_capture_backup(device)
    with cleanup_after_capture(device):
        device.stop_middor()
        device.launch("-n", MAIN_ACTIVITY)
        steps = (
            (LANDING, "Open Clock's Stopwatch tab, enable horizontal flip and grant Middor's required permissions, then return to the landing screen."),
            (CONSENT, "Tap Start Mirror Display Overlay and select single-app sharing. Leave the consent dialog open."),
            (PICKER, "Continue to Android's app picker. Keep Clock visible without selecting it yet."),
            (MIRROR, "Choose Clock on its Stopwatch screen. Wait for the flipped image and Middor menu icon."),
            (SETTINGS, "Close the mirror, return to Middor and open Settings at the top of the page."),
            (HELP, "Return to the landing screen and open Help at the top of the page."),
        )
        for name, instruction in steps:
            print(f"\n{name}: {instruction}", flush=True)
            while True:
                answer = input("Press Enter when the screen is ready, or q to cancel: ").strip().lower()
                if answer == "q":
                    raise CaptureError("Screenshot capture cancelled.")
                if not answer:
                    break
            screenshots.capture(name)


def main():
    parser = argparse.ArgumentParser(
        description=__doc__,
        epilog=(
            "Use an unlocked, English, portrait Android 14 QPR2 or newer test device with one Clock app installed. "
            "Grant Middor's overlay permission on physical phones. After an interrupted capture, "
            "use --restore-only before opening Middor again."
        ),
    )
    parser.add_argument(
        "-s", "--serial", help="ADB device serial (defaults to ANDROID_SERIAL or the only attached device)"
    )
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument(
        "--guided", action="store_true", help="Confirm each screen manually instead of navigating with UI Automator"
    )
    mode.add_argument(
        "--restore-only", action="store_true", help="Restore an interrupted capture's device backup without building or taking screenshots"
    )
    args = parser.parse_args()
    try:
        executable = adb_path()
        serial = select_serial(
            run_adb(executable, "devices").decode(errors="replace"),
            args.serial or os.environ.get("ANDROID_SERIAL"),
        )
        device = Device(executable, serial)
        sdk = device.shell("getprop", "ro.build.version.sdk")
        if (
            not sdk.isdigit()
            or int(sdk) < 34
            or device.shell("getprop", "sys.boot_completed") != "1"
        ):
            raise CaptureError("Use a fully booted Android 14 QPR2 or newer test device.")

        if args.restore_only:
            if not restore_capture_setup(device):
                print("No interrupted screenshot capture to restore.")
            return 0

        check_installed_capture_backup(device)
        print(f"Building Middor for screenshot capture on {serial}", flush=True)
        wrapper = ROOT / ("gradlew.bat" if os.name == "nt" else "gradlew")
        subprocess.run([str(wrapper), ":app:assembleDebug"], cwd=ROOT, check=True)
        # A backup may have appeared while Gradle was building the APK.
        check_installed_capture_backup(device)
        device.run("install", "-r", str(APK), timeout=180)
        require_no_capture_backup(device)
        with tempfile.TemporaryDirectory(
            prefix=".middor-screenshots-", dir=OUTPUT.parent
        ) as staging:
            screenshots = ScreenshotSet(device, Path(staging))
            if args.guided:
                guided_capture(device, screenshots)
            else:
                automatic_capture(device, screenshots)
            screenshots.publish(OUTPUT)
        print(f"Updated all {len(SCREENSHOTS)} screenshots in {OUTPUT.relative_to(ROOT)}")
        return 0
    except (CaptureError, OSError, subprocess.SubprocessError, EOFError) as error:
        print(f"Error: {error}", file=sys.stderr)
        return 1
    except KeyboardInterrupt:
        print("\nScreenshot capture cancelled.", file=sys.stderr)
        return 130


if __name__ == "__main__":
    sys.exit(main())
