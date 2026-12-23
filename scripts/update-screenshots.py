#!/usr/bin/env python3
"""Capture the store and README screenshots from a real Android display."""

import argparse
from contextlib import contextmanager
import os
from pathlib import Path
import re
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
TOUCH_MODES = ("Remapped", "Blocked", "Pass-through")
BLOCKED_MODE = "Blocked"
OVERLAY_OP = "SYSTEM_ALERT_WINDOW"
APP_OP_MODES = {"allow", "ignore", "deny", "default", "foreground"}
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


def run_adb(executable, *args, timeout=30):
    result = subprocess.run(
        [executable, *args], capture_output=True, timeout=timeout, check=False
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
        self.ui_path = f"/data/local/tmp/middor-screenshots-{os.getpid()}.xml"

    def run(self, *args, timeout=30):
        return run_adb(self.executable, "-s", self.serial, *args, timeout=timeout)

    def shell(self, *args):
        return self.run("shell", *args).decode(errors="replace").strip()

    def launch(self, *args):
        output = self.shell("am", "start", "-W", *args)
        if "Status: ok" not in output:
            raise CaptureError(f"Could not launch activity: {output}")

    def stop_middor(self):
        self.shell("am", "force-stop", PACKAGE)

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


def require_switch(tree, label, checked):
    row = find_node(tree, PACKAGE, label)
    if row is not None:
        _, top, right, bottom = bounds(row)
        y = (top + bottom) // 2
        for node in tree.iter("node"):
            area = bounds(node)
            if (
                node.get("package") == PACKAGE
                and node.get("class") == "android.widget.Switch"
                and area
                and area[0] >= right
                and area[1] <= y < area[3]
            ):
                if node.get("checked") == str(checked).lower():
                    return
                break
    state = "on" if checked else "off"
    raise CaptureError(
        f"Set {label} {state} in Middor Settings before capturing, or use --guided."
    )


def visible_touch_modes(tree):
    return [mode for mode in TOUCH_MODES if find_node(tree, PACKAGE, mode) is not None]


def selected_touch_mode(tree):
    modes = visible_touch_modes(tree)
    # A dropdown contains several mode labels. Only use the value on the Settings row.
    if find_node(tree, PACKAGE, "Touch mode") is not None and len(modes) == 1:
        return modes[0]
    return None


def wait_for_touch_mode(device, expected=None):
    options = (expected,) if expected is not None else TOUCH_MODES
    return wait_for_ui(
        device, PACKAGE, *options, predicate=lambda tree: selected_touch_mode(tree) in options
    )


def select_touch_mode(device, settings, target):
    current = selected_touch_mode(settings)
    if current is None:
        raise CaptureError("Could not read the selected Middor touch mode. Try --guided.")
    if current == target:
        return
    device.tap(find_node(settings, PACKAGE, current))
    menu = wait_for_ui(
        device, PACKAGE, target, predicate=lambda tree: len(visible_touch_modes(tree)) > 1
    )
    device.tap(find_node(menu, PACKAGE, target))
    wait_for_touch_mode(device, target)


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
        device.shell("appops", "get", "--user", "current", PACKAGE, OVERLAY_OP)
    )


def set_overlay_appop(device, mode):
    # Change only Middor's package app-op, not the UID or any other permission.
    device.shell("appops", "set", "--user", "current", PACKAGE, OVERLAY_OP, mode)
    package_mode, uid_mode = overlay_appop(device)
    if package_mode != mode:
        raise CaptureError(f"Could not set Middor's overlay permission to {mode}.")
    return package_mode, uid_mode


def restore_touch_mode(device, original):
    device.launch("-n", MAIN_ACTIVITY)
    wait_for_ui(device, PACKAGE, START_BUTTON)
    click(device, PACKAGE, "Settings")
    settings = wait_for_touch_mode(device)
    # UserSettings loads asynchronously after a cold start. Re-read before treating its
    # initial default value as the persisted mode.
    time.sleep(0.5)
    settings = wait_for_touch_mode(device)
    select_touch_mode(device, settings, original)
    # Changing the preference is asynchronous. Let the settings screen settle before the app is stopped.
    device.back()
    wait_for_ui(device, PACKAGE, START_BUTTON)


@contextmanager
def blocked_capture_setup(device, settings):
    """Temporarily prepare only the permissions and mode needed by the live mirror."""
    original_mode = selected_touch_mode(settings)
    if original_mode is None:
        raise CaptureError("Could not read the selected Middor touch mode. Try --guided.")
    original_op, uid_mode = overlay_appop(device)
    if uid_mode not in (None, "default", "allow"):
        raise CaptureError("Middor has a UID-level overlay restriction. Grant Overlay or use --guided.")
    needs_overlay = original_op != "allow" and uid_mode != "allow"
    if needs_overlay and not device.is_emulator():
        raise CaptureError(
            "Grant Middor's Overlay permission on the test phone, or use --guided. "
            "Automatic temporary permission grants are limited to emulators."
        )

    restore_op = False
    restore_mode = False
    capture_failed = False
    try:
        if needs_overlay:
            restore_op = True
            print("Temporarily granting Middor the overlay permission", flush=True)
            _, new_uid_mode = set_overlay_appop(device, "allow")
            if new_uid_mode not in (None, "default", "allow"):
                raise CaptureError("A UID-level restriction still prevents the overlay.")
            settings = wait_for_touch_mode(device, original_mode)
        if original_mode != BLOCKED_MODE:
            restore_mode = True
            print(f"Temporarily switching touch mode from {original_mode} to Blocked", flush=True)
            select_touch_mode(device, settings, BLOCKED_MODE)
        yield
    except BaseException:
        capture_failed = True
        raise
    finally:
        if restore_mode or restore_op:
            errors = []

            def attempt(description, restore):
                try:
                    restore()
                except (CaptureError, OSError, subprocess.SubprocessError) as error:
                    errors.append(f"{description}: {error}")

            try:
                # Release the live overlay before restoring the mode or revoking its permission.
                attempt("stop mirror", device.stop_middor)
                if restore_mode:
                    attempt(
                        f"restore {original_mode} touch mode",
                        lambda: restore_touch_mode(device, original_mode),
                    )
            finally:
                if restore_op:
                    attempt(
                        f"restore overlay permission to {original_op}",
                        lambda: set_overlay_appop(device, original_op),
                    )

            if errors:
                message = "Could not restore capture device settings. " + ". ".join(errors)
                if capture_failed:
                    print(f"Warning: {message}", file=sys.stderr)
                else:
                    # Do not publish a new screenshot set if temporary setup could not be undone.
                    raise CaptureError(message)
            else:
                print("Restored the original Middor touch mode and overlay permission", flush=True)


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
    clock = open_clock(device)
    device.launch("-n", MAIN_ACTIVITY)
    wait_for_ui(device, PACKAGE, START_BUTTON)
    screenshots.capture(LANDING)

    click(device, PACKAGE, "Settings")
    settings = wait_for_touch_mode(device)
    require_switch(settings, "Flip Horizontally", True)
    require_switch(settings, "Rotate 180°", False)
    # Show the actual user preferences rather than the temporary capture configuration.
    screenshots.capture(SETTINGS)
    with blocked_capture_setup(device, settings):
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
    device.launch("-n", MAIN_ACTIVITY)
    steps = (
        (LANDING, "Prepare the device as described in scripts/README.md and return to the landing screen."),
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
        description=__doc__, epilog="Use a dedicated test device. See scripts/README.md for setup."
    )
    parser.add_argument(
        "-s", "--serial", help="ADB device serial (defaults to ANDROID_SERIAL or the only attached device)"
    )
    parser.add_argument(
        "--guided", action="store_true", help="Confirm each screen manually instead of navigating with UI Automator"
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

        print(f"Building Middor for screenshot capture on {serial}", flush=True)
        wrapper = ROOT / ("gradlew.bat" if os.name == "nt" else "gradlew")
        subprocess.run([str(wrapper), ":app:assembleDebug"], cwd=ROOT, check=True)
        device.run("install", "-r", str(APK), timeout=180)
        try:
            device.stop_middor()
            with tempfile.TemporaryDirectory(
                prefix=".middor-screenshots-", dir=OUTPUT.parent
            ) as staging:
                screenshots = ScreenshotSet(device, Path(staging))
                if args.guided:
                    guided_capture(device, screenshots)
                else:
                    automatic_capture(device, screenshots)
                screenshots.publish(OUTPUT)
        finally:
            try:
                device.cleanup()
            except (CaptureError, OSError, subprocess.TimeoutExpired) as error:
                print(
                    f"Warning: could not stop Middor or clean up the device: {error}", file=sys.stderr
                )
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
