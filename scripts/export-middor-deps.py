#!/usr/bin/env python3
"""Export Middor's Linux x86-64 build dependencies, optionally verifying builds."""
from __future__ import annotations

import argparse
import hashlib
import os
import platform
import re
import shutil
import subprocess
import sys
import tempfile
import xml.etree.ElementTree as ET
from pathlib import Path
from urllib.parse import quote, urljoin

SDK_REPOSITORY = "https://dl.google.com/android/repository/"
ASSEMBLE_TASKS = (":app:assembleDebug", ":app:assembleRelease", ":app:bundleRelease")
REQUIRED_TASKS = (*ASSEMBLE_TASKS, ":app:testDebugUnitTest", ":app:lint")
INPUT_PATHS = (
    "app/src", "gradle", "buildSrc", "build-logic", "scripts",
    "*.gradle", "*.gradle.kts", "gradle.properties",
)

DOCKERFILE = """\
FROM ubuntu:24.04
RUN apt-get update && DEBIAN_FRONTEND=noninteractive apt-get install -y --no-install-recommends \
    ca-certificates curl unzip zip git python3 libstdc++6 libgcc-s1 zlib1g \
    libfontconfig1 libfreetype6 libx11-6 libxext6 libxi6 libxrender1 libxtst6 \
    libgl1 libasound2t64 libncurses6 && rm -rf /var/lib/apt/lists/*
"""

GRADLE_INIT = """\
gradle.beforeProject { project ->
    project.pluginManager.withPlugin('com.android.application') {
        project.extensions.getByName('androidComponents').finalizeDsl({ android ->
            def release = android.buildTypes.findByName('release')
            if (release != null) {
                release.signingConfig = null
            }
        } as org.gradle.api.Action)
    }
    // Report the registered task paths for online and offline builds.
    project.tasks.register('listExportTasks') {
        doLast {
            project.tasks.names.sort().each { name ->
                logger.lifecycle("EXPORT_TASK ${project.path == ':' ? '' : project.path}:${name}")
            }
            if (project.path == ':app') {
                def android = project.extensions.getByName('android')
                logger.lifecycle("EXPORT_BUILD_TOOLS ${android.buildToolsVersion}")
                logger.lifecycle("EXPORT_MIN_SDK ${android.defaultConfig.minSdk}")
            }
        }
    }
    // Resolve external artifact files for every resolvable configuration.
    project.tasks.register('resolveExportDependencies') {
        doLast {
            def failures = []
            def robolectricClasspath = []
            if (project.path == ':app') {
                // Resolve lazy SDK tool providers, including AGP's Maven AAPT2 binary.
                def sdk = project.extensions.getByName('androidComponents').sdkComponents
                def tools = sdk.bootClasspath.get().collect { it.asFile } + [
                    sdk.adb.get().asFile,
                    sdk.aidl.get().executable.get().asFile,
                    sdk.aapt2.get().executable.get().asFile
                ]
                tools.each { file ->
                    if (!file.isFile()) {
                        throw new GradleException("Missing Android SDK dependency: ${file}")
                    }
                    logger.lifecycle("Resolved Android SDK dependency: ${file}")
                }
            }
            project.configurations.toList().findAll { it.canBeResolved }.sort { it.name }.each { configuration ->
                def path = "${project.path == ':' ? '' : project.path}:${configuration.name}"
                try {
                    def files = configuration.incoming.artifactView {
                        componentFilter { it instanceof org.gradle.api.artifacts.component.ModuleComponentIdentifier }
                    }.files.files
                    logger.lifecycle("Resolved ${path}: ${files.size()} external artifacts")
                    if (project.path == ':app' && configuration.name == 'debugUnitTestRuntimeClasspath') {
                        robolectricClasspath = files.findAll { it.isFile() && it.name.endsWith('.jar') }
                    }
                } catch (Exception failure) {
                    logger.error("Failed to resolve ${path}", failure)
                    failures.add(path)
                }
            }
            if (!failures.empty) {
                throw new GradleException("Unresolved export configurations: ${failures.join(', ')}")
            }
            if (project.path == ':app') {
                if (robolectricClasspath.empty) {
                    throw new GradleException('Missing debug unit test JAR classpath')
                }
                new File(System.getenv('EXPORT_ROBO_CLASSPATH')).setText(
                    robolectricClasspath.collect { it.absolutePath }.join(System.lineSeparator()), 'UTF-8'
                )
            }
        }
    }
    project.tasks.withType(org.gradle.api.tasks.testing.Test).configureEach {
        // Include the assertion and causal stack in the exported build log.
        testLogging {
            events 'failed'
            exceptionFormat = 'full'
            showCauses = true
            showStackTraces = true
        }
        systemProperty 'maven.repo.local', System.getenv('EXPORT_ROBO_MAVEN')
        systemProperty 'robolectric.dependency.repo.url', 'https://repo.maven.apache.org/maven2'
        if (System.getenv('EXPORT_OFFLINE') == '1') {
            systemProperty 'robolectric.offline', 'true'
            systemProperty 'robolectric.dependency.dir', System.getenv('EXPORT_ROBO_FLAT')
        }
    }
}
"""

# Use the resolved Robolectric implementation to discover the SDK JAR versions.
# These runtime downloads are not part of Gradle's test dependency configurations.
ROBOLECTRIC_EXPORT = """\
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.TreeSet;
import org.robolectric.plugins.DefaultSdkProvider;
import org.robolectric.plugins.LegacyDependencyResolver;

class ExportRobolectricSdks {
    public static void main(String[] args) throws IOException {
        int minSdk = Integer.parseInt(args[0]);
        var cache = Path.of(System.getProperty("maven.repo.local")).toRealPath();
        var provider = new DefaultSdkProvider(new LegacyDependencyResolver(System.getProperties()));
        boolean resolved = false;
        for (var sdk : new TreeSet<>(provider.getSdks())) {
            if (!sdk.isSupported() || sdk.getApiLevel() < minSdk) {
                continue;
            }
            var jar = sdk.getJarPath();
            if (!Files.isRegularFile(jar) || !jar.toRealPath().startsWith(cache)) {
                throw new IllegalStateException("Robolectric SDK not in export cache: " + jar);
            }
            System.out.println("Resolved Robolectric SDK " + sdk.getApiLevel() + ": " + jar);
            resolved = true;
        }
        if (!resolved) {
            throw new IllegalStateException("No supported Robolectric SDK at or above " + minSdk);
        }
    }
}
"""


def say(message: str) -> None:
    print(message, file=sys.stderr, flush=True)


def logged(command: list, log: Path, *, env: dict, cwd=None, stdin=None, append=False) -> int:
    with log.open("a" if append else "w", encoding="utf-8") as output:
        with subprocess.Popen(
            command, cwd=cwd, env=env, stdin=stdin, stdout=subprocess.PIPE,
            stderr=subprocess.STDOUT, encoding="utf-8", errors="replace",
        ) as process:
            for line in process.stdout:
                output.write(line)
                print(line, end="", flush=True)
            return process.wait()


def digest(path: Path, algorithm: str = "sha256") -> str:
    checksum = hashlib.new(algorithm)
    with path.open("rb") as stream:
        for block in iter(lambda: stream.read(1024 * 1024), b""):
            checksum.update(block)
    return checksum.hexdigest()


def download(url: str, destination: Path) -> None:
    subprocess.run(
        ["curl", "-q", "--fail", "--location", "--silent", "--show-error", "--retry", "3",
         "--connect-timeout", "30", "--output", destination, url],
        check=True,
    )


def compile_sdk(project: Path) -> str:
    source = (project / "app/build.gradle.kts").read_text(encoding="utf-8")
    source = re.sub(r"/\*.*?\*/|//[^\n]*", "", source, flags=re.S)
    if len(re.findall(r"^\s*compileSdk\s*(?:=|\{)", source, flags=re.M)) != 1:
        raise ValueError("Expected exactly one literal app compileSdk declaration")
    legacy = re.search(r"^\s*compileSdk\s*=\s*(\d+)[ \t]*$", source, flags=re.M)
    if legacy:
        return f"{legacy[1]}.0"
    release = re.search(
        r"^\s*compileSdk\s*\{\s*version\s*=\s*release\(\s*(\d+)\s*\)"
        r"\s*(?:\{\s*minorApiLevel\s*=\s*(\d+)\s*\})?\s*\}",
        source, flags=re.M,
    )
    if not release:
        raise ValueError("Unsupported app compileSdk declaration")
    return f'{release[1]}.{release[2] or "0"}'


def command_line_tools(repository: ET.Element) -> tuple[str, str, int]:
    choices = []
    for package in repository.iter("remotePackage"):
        path = package.get("path", "")
        if not path.startswith("cmdline-tools;") or package.findtext("obsolete") == "true":
            continue
        channel = package.find("channelRef")
        if channel is not None and channel.get("ref") != "channel-0":
            continue
        if package.find("revision/preview") is not None:
            continue
        version = tuple(
            int(package.findtext(f"revision/{key}", "0")) for key in ("major", "minor", "micro")
        )
        for archive in package.findall("archives/archive"):
            if archive.findtext("host-os") != "linux":
                continue
            if archive.findtext("host-arch", "x86_64") not in ("x86_64", "x64", "amd64"):
                continue
            url = archive.findtext("complete/url")
            checksum = archive.findtext("complete/checksum")
            size = archive.findtext("complete/size")
            if url and checksum and size:
                choices.append((
                    version, path == "cmdline-tools;latest",
                    urljoin(SDK_REPOSITORY, url), checksum.strip(), int(size),
                ))
    if not choices:
        raise ValueError("No stable Linux Android SDK command-line tools archive found")
    return max(choices)[2:]


def accept_repository_licenses(repository: ET.Element, sdk: Path, log: Path) -> None:
    licenses = sdk / "licenses"
    licenses.mkdir(exist_ok=True)
    with log.open("w", encoding="utf-8") as output:
        for license in repository.iter("license"):
            name = license.get("id", "")
            if not re.fullmatch(r"[a-zA-Z0-9_-]+", name) or not license.text:
                raise ValueError("Invalid license in Android SDK repository")
            checksum = hashlib.sha1(license.text.encode("utf-8")).hexdigest()
            path = licenses / name
            accepted = path.read_text(encoding="utf-8").splitlines() if path.exists() else []
            if checksum not in accepted:
                path.write_text("\n".join([*accepted, checksum]) + "\n", encoding="utf-8")
            output.write(f"Accepted {name}: {checksum}\n")


def sdk_installer(sdk: Path, env: dict) -> tuple[list, bool]:
    tools = sdk / "cmdline-tools/latest"
    android_cli = next(
        (path for path in (tools / "bin/android", tools / "android") if os.access(path, os.X_OK)),
        None,
    )
    if android_cli:
        return [android_cli, "--no-metrics", f"--sdk={sdk}"], True
    sdkmanager = tools / "bin/sdkmanager"
    if not os.access(sdkmanager, os.X_OK):
        raise ValueError("No Android SDK installer found")
    # Older sdkmanager releases do not accept Android CLI's --no-metrics flag.
    # Probe with metrics disabled where possible and retain the analytics opt-out.
    help_result = subprocess.run(
        [sdkmanager, "--no-metrics", "--help"], env=env, stdout=subprocess.PIPE,
        stderr=subprocess.STDOUT, encoding="utf-8", errors="replace",
    )
    advertised = re.search(r"(?<![\w-])--no-metrics(?![\w-])", help_result.stdout)
    rejected = re.search(r"(?im)^.*(?:unknown|unrecognized|invalid|unsupported).*--no-metrics",
                         help_result.stdout)
    metrics = ["--no-metrics"] if help_result.returncode == 0 and advertised and not rejected else []
    return [sdkmanager, *metrics, f"--sdk_root={sdk}"], False


def install_sdk_package(
    installer: tuple[list, bool], candidates: list[tuple[str, Path]], env: dict, output: Path,
) -> None:
    prefix, android_cli = installer
    if any(marker.is_file() for _, marker in candidates):
        return
    for channel, number in (("stable", 0), ("beta", 1), ("canary", 3)):
        for package, marker in candidates:
            say(f"Installing {package} from the {channel} channel...")
            if android_cli:
                flags = [] if channel == "stable" else [f"--{channel}"]
                command = [*prefix, "sdk", "install", *flags, package]
            else:
                command = [*prefix, f"--channel={number}", "--install", package]
            with subprocess.Popen(["yes"], stdout=subprocess.PIPE) as answers:
                try:
                    status = logged(
                        command, output / "sdk-install.log", env=env, stdin=answers.stdout, append=True
                    )
                finally:
                    answers.stdout.close()
            if status == 0 and marker.is_file():
                return
    names = ", ".join(package for package, _ in candidates)
    raise ValueError(f"Unable to install required Android SDK package: {names}. See sdk-install.log")


def install_sdk(root: Path, sdk_version: str, env: dict, output: Path) -> tuple[list, bool]:
    say("Downloading Android SDK command-line tools...")
    sdk = root / "sdk"
    repository_xml = root / "sdk-repository.xml"
    download(urljoin(SDK_REPOSITORY, "repository2-1.xml"), repository_xml)
    repository = ET.parse(repository_xml).getroot()
    for element in repository.iter():
        element.tag = element.tag.rsplit("}", 1)[-1]
    url, checksum, length = command_line_tools(repository)
    archive = root / "cmdline.zip"
    download(url, archive)
    algorithm = {40: "sha1", 64: "sha256"}.get(len(checksum))
    if not algorithm or archive.stat().st_size != length or digest(archive, algorithm) != checksum.lower():
        raise ValueError("Android SDK command-line tools archive failed verification")
    unpacked = root / "cmdline-unpacked"
    subprocess.run(["unzip", "-q", archive, "-d", unpacked], check=True)
    tools = sdk / "cmdline-tools/latest"
    tools.parent.mkdir()
    (unpacked / "cmdline-tools").rename(tools)
    archive.unlink()
    accept_repository_licenses(repository, sdk, output / "sdk-licenses.log")

    installer = sdk_installer(sdk, env)
    versions = [sdk_version]
    if sdk_version.endswith(".0"):
        versions.append(sdk_version.removesuffix(".0"))
    install_sdk_package(
        installer,
        [(f"platforms;android-{version}", sdk / f"platforms/android-{version}/android.jar")
         for version in versions],
        env, output,
    )
    install_sdk_package(installer, [("platform-tools", sdk / "platform-tools/adb")], env, output)
    return installer


def prepare_worker(root: Path, source: Path, *, offline: bool) -> dict:
    shutil.copytree(source, root / "project")
    user_home = root / "home"
    android_user = user_home / ".android"
    for directory in ("gradle-home", "sdk", "robolectric-maven", "robolectric-flat", "tmp"):
        (root / directory).mkdir()
    android_user.mkdir(parents=True)
    (user_home / ".androidrc").write_text("--no-metrics\n", encoding="utf-8")
    (android_user / "analytics.settings").write_text('{"hasOptedIn":false}\n', encoding="utf-8")
    (root / "gradle-home/gradle.properties").write_text(
        "org.gradle.java.installations.auto-detect=false\n"
        "org.gradle.java.installations.auto-download=false\n"
        "org.gradle.java.installations.fromEnv=JAVA_HOME\n"
        "org.gradle.vfs.watch=false\n"
        "kotlin.internal.collectFUSMetrics=false\n",
        encoding="utf-8",
    )
    (root / "export.init.gradle").write_text(GRADLE_INIT, encoding="utf-8")

    env = os.environ.copy()
    for key in (
        "ANDROID_SDK_HOME", "ANDROID_NDK_HOME", "ANDROID_NDK_ROOT", "REPO_OS_OVERRIDE",
        "JAVA_OPTS", "GRADLE_OPTS", "JDK_JAVA_OPTIONS", "_JAVA_OPTIONS", "GRADLE_RO_DEP_CACHE",
        "KEYSTORE_PASSWORD", "KEY_ALIAS", "KEY_PASSWORD",
    ):
        env.pop(key, None)
    sdk = str(root / "sdk")
    env.update(
        HOME=str(user_home), ANDROID_USER_HOME=str(android_user), ANDROID_HOME=sdk,
        ANDROID_SDK_ROOT=sdk, DO_NOT_TRACK="1", GRADLE_USER_HOME=str(root / "gradle-home"),
        JAVA_HOME=str(root / "jdk"), PATH=f'{root / "jdk/bin"}{os.pathsep}{env.get("PATH", os.defpath)}',
        TMPDIR=str(root / "tmp"),
        JAVA_TOOL_OPTIONS=f'-Duser.home="{user_home}" -Djava.io.tmpdir="{root / "tmp"}"',
        EXPORT_ROBO_MAVEN=str(root / "robolectric-maven"),
        EXPORT_ROBO_CLASSPATH=str(root / "robolectric-classpath.txt"),
        EXPORT_ROBO_FLAT=str(root / "robolectric-flat"), EXPORT_OFFLINE="1" if offline else "0",
    )
    return env


def install_jdk(root: Path, exchange: Path, env: dict, output: Path) -> None:
    archive = exchange / "jdk-archive.tar.gz"
    if not archive.is_file():
        properties = (root / "project/gradle/gradle-daemon-jvm.properties").read_text(encoding="utf-8")
        match = re.search(r"^toolchainUrl\.LINUX\.X86_64=(.+)$", properties, flags=re.M)
        url = match[1].strip().replace(r"\:", ":") if match else ""
        if not url.startswith("https://"):
            raise ValueError("Missing Linux x86-64 daemon JVM URL")
        say("Downloading the project-pinned Linux JDK...")
        archive = root / "jdk-download.tar.gz"
        download(url, archive)
    else:
        say("Using the supplied Linux JDK archive")
    jdk = root / "jdk"
    jdk.mkdir()
    subprocess.run(["tar", "-xzf", archive, "--strip-components=1", "-C", jdk], check=True)
    if archive.parent == root:
        archive.unlink()
    if not os.access(jdk / "bin/javac", os.X_OK):
        raise ValueError("Downloaded JVM is not a JDK")
    settings = subprocess.check_output(
        [jdk / "bin/java", "-XshowSettings:properties", "-version"],
        env=env, stderr=subprocess.STDOUT, text=True,
    )
    keys = ("java.vendor", "java.version", "java.runtime.version", "java.specification.version",
            "os.arch", "os.name")
    props = dict(re.findall(r"^\s*(\S+)\s+= ([^\n]+)", settings, flags=re.M))
    (output / "jdk-info.txt").write_text(
        "".join(f"{key} = {props[key]}\n" for key in keys if key in props), encoding="utf-8",
    )
    if (props.get("java.vendor") != "JetBrains" or props.get("java.specification.version") != "21"
            or props.get("os.arch") not in ("amd64", "x86_64") or props.get("os.name") != "Linux"):
        raise ValueError("Expected a Linux x86-64 JetBrains JDK 21. See jdk-info.txt")


def gradle(root: Path, env: dict, jobs: int, log: Path, *tasks: str) -> int:
    return logged(
        ["./gradlew", "--no-scan", "--no-daemon", "--no-watch-fs", "--no-configuration-cache", "--no-build-cache",
         f"--max-workers={jobs}", "--console=plain", "--warning-mode=all", "--stacktrace",
         "-Pkotlin.internal.collectFUSMetrics=false", "--init-script", root / "export.init.gradle", *tasks],
        log, env=env, cwd=root / "project",
    )


def export_tasks(log: Path) -> list[str]:
    registered = set(re.findall(r"^EXPORT_TASK (:\S+)$", log.read_text(encoding="utf-8"), flags=re.M))
    missing = set(REQUIRED_TASKS) - registered
    if missing:
        raise ValueError(f"Required export tasks are missing: {', '.join(sorted(missing))}")
    formatting = [task for task in (":spotlessApply", ":checkFormatting") if task in registered]
    variants = sorted(task for task in registered if re.fullmatch(r":app:assemble.+AndroidTest", task))
    tests = sorted(task for task in registered if re.fullmatch(r":app:test.+UnitTest", task))
    linters = [task for task in (":app:lintDebug", ":app:lintRelease") if task in registered]
    return [*formatting, *ASSEMBLE_TASKS, *variants, *tests, ":app:lint", *linters]


def export_sdk_requirements(log: Path) -> tuple[str, int]:
    report = log.read_text(encoding="utf-8")
    tools = re.findall(r"^EXPORT_BUILD_TOOLS (\d+\.\d+\.\d+(?:[- ]rc\d+)?)$", report, re.M)
    levels = re.findall(r"^EXPORT_MIN_SDK (\d+)$", report, re.M)
    if len(tools) != 1 or len(levels) != 1:
        raise ValueError("Missing or ambiguous Android SDK requirements. See gradle-tasks.log")
    return tools[0].replace(" ", "-"), int(levels[0])


def prefetch_robolectric(root: Path, env: dict, output: Path, min_sdk: int, phase: str) -> int:
    classpath = Path(env["EXPORT_ROBO_CLASSPATH"]).read_text(encoding="utf-8").splitlines()
    if not classpath or any(not Path(jar).is_file() for jar in classpath):
        raise ValueError("Missing resolved Robolectric classpath")
    source = root / "ExportRobolectricSdks.java"
    source.write_text(ROBOLECTRIC_EXPORT, encoding="utf-8")
    # Cover the app's supported SDK range, including Robolectric's latest resource SDK,
    # without hard-coding the artifact versions or parsing test annotations.
    command = [
        root / "jdk/bin/java", "-cp", os.pathsep.join(classpath),
        f'-Dmaven.repo.local={env["EXPORT_ROBO_MAVEN"]}',
        "-Drobolectric.dependency.repo.url=https://repo.maven.apache.org/maven2",
    ]
    if phase == "offline":
        command += [
            "-Drobolectric.offline=true",
            f'-Drobolectric.dependency.dir={env["EXPORT_ROBO_FLAT"]}',
        ]
    return logged(
        [*command, source, str(min_sdk)], output / f"{phase}-robolectric.log", env=env,
        cwd=root / "project",
    )


def phase_flags(phase: str) -> list[str]:
    flags = ["--continue", "-Pandroid.builder.sdkDownload=false"]
    if phase == "offline":
        flags.append("--offline")
    return flags


def resolve_dependencies(root: Path, env: dict, jobs: int, output: Path, phase: str, min_sdk: int) -> int:
    resolve = gradle(
        root, env, jobs, output / f"{phase}-resolve.log",
        *phase_flags(phase), "resolveExportDependencies",
    )
    if not resolve:
        resolve = prefetch_robolectric(root, env, output, min_sdk, phase)
    (output / f"{phase}-resolve-exit-code.txt").write_text(f"{resolve}\n", encoding="utf-8")
    return resolve


def run_checks(root: Path, env: dict, jobs: int, output: Path, tasks: list[str], phase: str) -> int:
    build = gradle(root, env, jobs, output / f"{phase}-build.log", *phase_flags(phase), *tasks)
    (output / f"{phase}-exit-code.txt").write_text(f"{build}\n", encoding="utf-8")
    return build


def archives(root: Path) -> list[tuple[str, Path, str, tuple[str, ...]]]:
    return [
        ("gradle-deps", root / "gradle-home", "caches/modules-2", ("*.lock", "gc.properties")),
        ("gradle-wrapper", root / "gradle-home", "wrapper/dists", ("*.lck", "*.lock", "*.part")),
        ("android-sdk", root / "sdk", ".", (
            "./cmdline-tools", "./.temp", "./.downloadIntermediates", "./.knownPackages",
        )),
        ("jdk-linux-x64", root, "jdk", ()),
        ("robolectric-maven", root / "robolectric-maven", ".", ()),
    ]


def warm_worker(exchange: Path, workspace: Path, jobs: int, verify: bool = False) -> None:
    root = workspace / "warm"
    output = exchange / "out"
    env = prepare_worker(root, exchange / "source", offline=False)
    install_jdk(root, exchange, env, output)
    sdk_version = compile_sdk(root / "project")
    with (output / "export-info.txt").open("a", encoding="utf-8") as info:
        info.write(f"compileSdk={sdk_version}\n")
    installer = install_sdk(root, sdk_version, env, output)

    say("Discovering Gradle tasks and SDK requirements...")
    task_log = output / "gradle-tasks.log"
    if gradle(root, env, jobs, task_log, "listExportTasks"):
        raise ValueError("Gradle task discovery failed. See gradle-tasks.log")
    tasks = export_tasks(task_log)
    (output / "tasks.txt").write_text("\n".join(tasks) + "\n", encoding="utf-8")
    build_tools, min_sdk = export_sdk_requirements(task_log)
    install_sdk_package(
        installer, [(f"build-tools;{build_tools}", root / "sdk/build-tools" / build_tools / "aidl")],
        env, output,
    )

    say("Resolving Gradle, Android SDK and Robolectric dependencies without building...")
    if resolve_dependencies(root, env, jobs, output, "online", min_sdk):
        raise ValueError("Dependency resolution failed. See online-resolve.log and online-robolectric.log")

    say("Creating portable archives...")
    for name, folder, member, exclusions in archives(root):
        subprocess.run(
            ["tar", "-czf", output / f"{name}.tar.gz", "-C", folder,
             *(f"--exclude={pattern}" for pattern in exclusions), member],
            check=True,
        )
    sdk = root / "sdk"
    with (output / "sdk-packages.txt").open("w", encoding="utf-8") as report:
        for properties in sorted(sdk.rglob("source.properties")):
            relative = properties.relative_to(sdk)
            if relative.parts[0] == "cmdline-tools":
                continue
            report.write(f"{relative}\n")
            for line in properties.read_text(encoding="utf-8").splitlines():
                if line.startswith(("Pkg.Revision=", "Pkg.Desc=", "Pkg.Path=")):
                    report.write(f"{line}\n")
    shutil.copy2(root / "project/gradle/wrapper/gradle-wrapper.properties", output)
    # Archive before the optional builds so offline verification tests the same
    # dependency-only export rather than dependencies fetched during a build.
    if verify:
        say("Running the optional online build checks...")
        if run_checks(root, env, jobs, output, tasks, "online"):
            say("Online checks failed. Retaining the dependency archives and build logs.")
    shutil.rmtree(root)


def verify_worker(exchange: Path, workspace: Path, jobs: int) -> int:
    root = workspace / "verify"
    output = exchange / "out"
    env = prepare_worker(root, exchange / "source", offline=True)
    say("Restoring exported archives into a fresh environment...")
    for name, folder, _, _ in archives(root):
        subprocess.run(["tar", "-xzf", output / f"{name}.tar.gz", "-C", folder], check=True)
    # Robolectric's offline resolver expects flat Maven-style filenames.
    for jar in (root / "robolectric-maven").rglob("*.jar"):
        (root / "robolectric-flat" / jar.name).symlink_to(jar)
    tasks = (output / "tasks.txt").read_text(encoding="utf-8").splitlines()
    _, min_sdk = export_sdk_requirements(output / "gradle-tasks.log")
    say("Resolving dependencies from the restored archives in offline mode...")
    resolve = resolve_dependencies(root, env, jobs, output, "offline", min_sdk)
    say("Running the checks with the restored archives in offline mode...")
    build = run_checks(root, env, jobs, output, tasks, "offline")
    return resolve or build


def snapshot_sources(project: Path, source: Path) -> None:
    def files(*args: str) -> list[str]:
        output = subprocess.check_output(["git", "-C", project, "ls-files", "-z", *args])
        return [os.fsdecode(path) for path in output.split(b"\0") if path]

    source.mkdir()
    tracked = files("--cached")
    untracked = files("--others", "--exclude-standard", "--", *INPUT_PATHS)
    for name in sorted(set(tracked + untracked)):
        relative = Path(name)
        if (
            set(relative.parts) & {".gradle", "build"}
            or relative.name in ("local.properties", ".env")
            or relative.name.startswith(".env.")
            or relative.suffix in (".jks", ".keystore", ".p12")
        ):
            continue
        file = project / relative
        if file.is_symlink() or not file.resolve().is_relative_to(project):
            raise ValueError(f"Unexpected source symlink: {name}")
        if file.is_file():
            destination = source / relative
            destination.parent.mkdir(parents=True, exist_ok=True)
            shutil.copy2(file, destination)


def finalize_output(output: Path, limit: int) -> None:
    for archive in sorted(output.glob("*.tar.gz")):
        length = archive.stat().st_size
        if length <= limit:
            continue
        count = (length + limit - 1) // limit
        width = max(3, len(str(count - 1)))
        with archive.open("rb") as source:
            for index in range(count):
                path = archive.with_name(f"{archive.name}.part-{index:0{width}d}")
                remaining = min(limit, length - index * limit)
                with path.open("xb") as target:
                    while remaining:
                        block = source.read(min(1024 * 1024, remaining))
                        if not block:
                            raise OSError(f"Unexpected end of archive: {archive.name}")
                        target.write(block)
                        remaining -= len(block)
        archive.unlink()
    with (output / "SHA256SUMS").open("w", encoding="utf-8") as manifest:
        for file in sorted(output.iterdir()):
            if file.is_file() and file.name != "SHA256SUMS":
                manifest.write(f"{digest(file)}  {file.name}\n")


def docker_workers(exchange: Path, jobs: int, verify: bool = False) -> int:
    say("Preparing a Linux x86-64 Docker worker...")
    image = subprocess.check_output(
        ["docker", "build", "--platform", "linux/amd64", "--quiet", "-"],
        input=DOCKERFILE, text=True,
    ).strip()
    volume = subprocess.check_output(["docker", "volume", "create"], text=True).strip()
    try:
        volume_mount = ["-v", f"{volume}:/work"]
        user = f"{os.getuid()}:{os.getgid()}"
        args = ["docker", "run", "--rm", "--platform", "linux/amd64"]
        subprocess.run([*args, *volume_mount, image, "chown", user, "/work"], check=True)
        args += ["--user", user, "-v", f"{exchange}:/exchange", *volume_mount]
        worker = [image, "python3", "/exchange/export.py", "--worker"]
        paths = ["/exchange", "/work", str(jobs)]
        warm_flags = ["--verify"] if verify else []
        subprocess.run([*args, "--network", "bridge", *worker, "warm", *paths, *warm_flags], check=True)
        if verify:
            return subprocess.run([*args, "--network", "none", *worker, "verify", *paths]).returncode
        return 0
    finally:
        subprocess.run(
            ["docker", "volume", "rm", volume], stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL
        )


def native_workers(exchange: Path, jobs: int, verify: bool = False) -> int:
    # Robolectric's native loader opens SDK JARs using the encoded file URL path.
    for candidate in (tempfile.gettempdir(), "/tmp", "/var/tmp"):
        directory = Path(candidate).resolve()
        if quote(str(directory)) != str(directory):
            continue
        try:
            workspace = tempfile.TemporaryDirectory(prefix="middor-export-", dir=directory)
            break
        except OSError:
            continue
    else:
        raise ValueError("Set TMPDIR to a writable directory with a URL-safe path for Robolectric")

    with workspace as directory:
        command = [sys.executable, exchange / "export.py", "--worker"]
        paths = [exchange, Path(directory).resolve(), str(jobs)]
        warm_flags = ["--verify"] if verify else []
        subprocess.run([*command, "warm", *paths, *warm_flags], check=True)
        if verify:
            return subprocess.run([*command, "verify", *paths]).returncode
        return 0


def linux_x64() -> bool:
    return platform.system() == "Linux" and platform.machine() in ("x86_64", "amd64")


def run_export(args: argparse.Namespace) -> int:
    project = args.project.resolve(strict=True)
    git_root = subprocess.check_output(["git", "-C", project, "rev-parse", "--show-toplevel"])
    if Path(os.fsdecode(git_root).rstrip("\n")).resolve() != project:
        raise ValueError("Select the root of the Git checkout")
    for name in ("gradlew", "app/build.gradle.kts", "gradle/gradle-daemon-jvm.properties"):
        if not (project / name).is_file():
            raise ValueError("Not a supported Middor checkout")
    jdk = args.jdk_archive.resolve(strict=True) if args.jdk_archive else None
    if jdk and not jdk.is_file():
        raise ValueError(f"JDK archive is not a file: {jdk}")

    if args.native:
        if not linux_x64():
            raise ValueError("--native requires Linux x86-64. Use Docker on macOS or ARM Linux.")
        for name in ("curl", "unzip", "tar", "gzip", "yes"):
            if shutil.which(name) is None:
                raise ValueError(f"Missing command: {name}")
    elif subprocess.run(
        ["docker", "info"], stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL,
    ).returncode:
        raise ValueError("Start the local Docker engine first")

    requested = args.output or project / "build/middor-deps-export"
    parent = requested.parent.resolve()
    output = parent / requested.name
    if output.exists() or output.is_symlink():
        raise ValueError(f"Output already exists: {output}")
    parent.mkdir(parents=True, exist_ok=True)

    commit = subprocess.check_output(["git", "-C", project, "rev-parse", "HEAD"], text=True).strip()
    modified = bool(subprocess.check_output(["git", "-C", project, "status", "--porcelain"]))
    exchange = Path(tempfile.mkdtemp(prefix=".middor-export-", dir=parent)).resolve()
    artifacts = exchange / "out"
    try:
        artifacts.mkdir()
        snapshot_sources(project, exchange / "source")
        if jdk:
            shutil.copy2(jdk, exchange / "jdk-archive.tar.gz")
        (artifacts / "export-info.txt").write_text(
            f"commit={commit}\nworking_tree={'modified' if modified else 'clean'}\n"
            "target=linux/amd64\nscope=all-project-build-dependencies\n"
            "android_cli_metrics=disabled\nandroid_sdk_analytics=opted_out\n"
            "gradle_build_scan=disabled\nkotlin_usage_metrics=disabled\n"
            f"verification={'online-and-offline' if args.verify else 'not-requested'}\n"
            f"offline_network_isolated={('no' if args.native else 'yes') if args.verify else 'not-run'}\n",
            encoding="utf-8",
        )
        worker = exchange / "export.py"
        shutil.copy2(Path(__file__).resolve(), worker)
        if args.native:
            status = native_workers(exchange, args.jobs, args.verify)
        else:
            status = docker_workers(exchange, args.jobs, args.verify)
        finalize_output(artifacts, args.part_bytes)

        reports = ["online-resolve-exit-code.txt"]
        if args.verify:
            reports.append("online-exit-code.txt")
        for report in reports:
            status = status or int((artifacts / report).read_text(encoding="utf-8"))
        if status:
            say("Export created, but a requested check failed. Review the export logs.")
        elif args.verify:
            say("Online and restored offline checks passed. Upload all archive files and SHA256SUMS.")
        else:
            say("Dependencies exported without build verification. Upload all archive files and SHA256SUMS.")
        return 1 if status else 0
    finally:
        if artifacts.is_dir() and any(artifacts.iterdir()):
            try:
                # Reserve the destination and publish on the same filesystem.
                output.mkdir()
                artifacts.rename(output)
            except OSError:
                say(f"Could not publish the export. Files remain in {artifacts}")
                raise
            say(f"Export files: {output}")
        shutil.rmtree(exchange)


def positive_int(value: str) -> int:
    number = int(value)
    if number < 1:
        raise argparse.ArgumentTypeError("expected a positive integer")
    return number


def main() -> int:
    if sys.argv[1:2] == ["--worker"]:
        parser = argparse.ArgumentParser()
        parser.add_argument("phase", choices=("warm", "verify"))
        parser.add_argument("exchange", type=Path)
        parser.add_argument("workspace", type=Path)
        parser.add_argument("jobs", type=positive_int)
        parser.add_argument("--verify", action="store_true", help="run online builds in the warm phase")
        args = parser.parse_args(sys.argv[2:])
        if not linux_x64():
            raise ValueError("Worker must be Linux x86-64")
        exchange, workspace = args.exchange.resolve(), args.workspace.resolve()
        if args.phase == "verify":
            return verify_worker(exchange, workspace, args.jobs)
        warm_worker(exchange, workspace, args.jobs, args.verify)
        return 0

    parser = argparse.ArgumentParser(
        description=(
            "Export Gradle, Android SDK, JDK and Robolectric dependencies without building by default. "
            "Use --verify to run online and restored offline build, unit test and lint checks. "
            "An Internet connection and a Linux x86-64 Docker worker are required by default."
        ),
    )
    parser.add_argument("--project", type=Path, default=Path.cwd(), help="Middor Git checkout root")
    parser.add_argument("--output", type=Path, help="new directory, defaults to PROJECT/build/middor-deps-export")
    parser.add_argument("--native", action="store_true", help="run directly on Linux x86-64")
    parser.add_argument(
        "--verify", action="store_true",
        help="run full online and restored offline build, formatting, unit test and lint checks",
    )
    parser.add_argument("--jdk-archive", type=Path, help="reuse a Linux x86-64 JetBrains JDK 21 .tar.gz")
    parser.add_argument("--part-bytes", type=positive_int, default=180_000_000, help="maximum archive part size")
    parser.add_argument("--jobs", type=positive_int, default=2, help="Gradle worker limit")
    parser.add_argument(
        "--accept-android-licenses", action="store_true",
        help="confirm that you have read and accept Android SDK licenses, including beta and canary",
    )
    args = parser.parse_args()
    if not args.accept_android_licenses:
        parser.error("read the Android SDK licenses and pass --accept-android-licenses")
    return run_export(args)


if __name__ == "__main__":
    try:
        sys.exit(main())
    except (OSError, ValueError, subprocess.CalledProcessError, ET.ParseError) as error:
        say(f"Error: {error}")
        sys.exit(1)
    except KeyboardInterrupt:
        sys.exit(130)
