#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-only
"""Run the Android vision toolkit's Android-free JVM regression suite.

This intentionally compiles the production helpers from the checkout. It does
not compile Android Bitmap/PRoot/tool-dispatch code, does not call a model, and
is not an Android/device or complete app validation.
"""
from __future__ import annotations

import hashlib
import os
from pathlib import Path
import re
import shutil
import subprocess
import urllib.request
import zipfile

ROOT = Path(__file__).resolve().parents[1]
OUT = ROOT / "build/vision-jvm"
CACHE = OUT / "dependencies"
CACHE.mkdir(parents=True, exist_ok=True)

ARTIFACTS = {
    "junit.jar": (
        "junit/junit/4.13.2/junit-4.13.2.jar",
        "8e495b634469d64fb8acfa3495a065cbacc8a0fff55ce1e31007be4c16dc57d3",
    ),
    "hamcrest.jar": (
        "org/hamcrest/hamcrest-core/1.3/hamcrest-core-1.3.jar",
        "66fdef91e9739348df7a096aa384a5685f4e875584cce89386a7a47251c4d8e9",
    ),
}
KOTLIN_ZIP = (
    "https://github.com/JetBrains/kotlin/releases/download/v2.1.0/kotlin-compiler-2.1.0.zip",
    "b6698d5728ad8f9edcdd01617d638073191d8a03139cc538a391b4e3759ad297",
)


def download(url: str, destination: Path, expected: str) -> Path:
    if destination.is_file() and hashlib.sha256(destination.read_bytes()).hexdigest() == expected:
        return destination
    with urllib.request.urlopen(url, timeout=90) as response:
        data = response.read()
    if hashlib.sha256(data).hexdigest() != expected:
        raise SystemExit(f"Checksum mismatch for {destination.name}")
    destination.write_bytes(data)
    return destination


def java17() -> tuple[str, dict[str, str]]:
    """Find a working JDK 17 and force matching JAVA_HOME/PATH (PaX-safe)."""
    candidates: list[str] = []
    configured = os.environ.get("JAVA_HOME")
    if configured:
        candidates.append(str(Path(configured) / "bin/java"))
    found = shutil.which("java")
    if found:
        candidates.append(found)
    candidates.extend(
        [
            "/usr/lib/jvm/java-17-openjdk/bin/java",
            "/usr/lib/jvm/jdk-17/bin/java",
            "/opt/java17/bin/java",
        ]
    )
    seen: set[str] = set()
    for candidate in candidates:
        path = str(Path(candidate))
        if path in seen or not Path(path).is_file():
            continue
        seen.add(path)
        probe = subprocess.run([path, "-version"], stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
                               text=True, env=os.environ.copy())
        match = re.search(r'version "(17)(?:[.\\-]|$)', probe.stdout)
        if probe.returncode == 0 and match:
            home = str(Path(path).resolve().parent.parent)
            env = os.environ.copy()
            env["JAVA_HOME"] = home
            env["PATH"] = str(Path(home) / "bin") + os.pathsep + env.get("PATH", "")
            return path, env
    raise SystemExit("A working JDK 17 is required (set JAVA_HOME to a Java 17 installation)")


def main() -> int:
    java, env = java17()
    for name, (maven_path, digest) in ARTIFACTS.items():
        download("https://repo.maven.apache.org/maven2/" + maven_path, CACHE / name, digest)
    compiler_zip = download(KOTLIN_ZIP[0], CACHE / "kotlin-compiler-2.1.0.zip", KOTLIN_ZIP[1])
    compiler = CACHE / "kotlinc"
    if not (compiler / "lib/kotlin-compiler.jar").is_file():
        with zipfile.ZipFile(compiler_zip) as archive:
            archive.extractall(CACHE)

    main_root = ROOT / "src/android/app/src/main/java/com/openminis/app/tools/vision"
    test_root = ROOT / "src/android/app/src/test/java/com/openminis/app/tools/vision"
    source_names = ("VisionImageCore.kt", "VisionEvidenceCore.kt", "VisionPathScope.kt")
    sources = [main_root / name for name in source_names]
    tests = sorted(test_root.glob("*Test.kt"))
    missing = [str(path.relative_to(ROOT)) for path in sources + tests if not path.is_file()]
    if missing:
        raise SystemExit("Missing vision JVM sources/tests:\n" + "\n".join(missing))
    if not tests:
        raise SystemExit("No pure vision JVM tests found")

    classes = OUT / "classes"
    if classes.exists():
        shutil.rmtree(classes)
    classes.mkdir(parents=True, exist_ok=True)
    classpath = os.pathsep.join(str(CACHE / name) for name in ARTIFACTS)
    compile_cmd = [
        java, "-cp", str(compiler / "lib/*"), "org.jetbrains.kotlin.cli.jvm.K2JVMCompiler",
        "-kotlin-home", str(compiler), "-jvm-target", "17", "-cp", classpath,
        "-d", str(classes), *map(str, sources + tests),
    ]
    compile_result = subprocess.run(compile_cmd, env=env, text=True,
                                    stdout=subprocess.PIPE, stderr=subprocess.STDOUT)
    (OUT / "compile-output.txt").write_text(compile_result.stdout, encoding="utf-8")
    if compile_result.returncode:
        print(compile_result.stdout, end="")
        return compile_result.returncode

    test_classes: list[str] = []
    for path in tests:
        content = path.read_text(encoding="utf-8")
        package = re.search(r"^package\s+([\w.]+)", content, re.MULTILINE)
        if not package:
            raise SystemExit(f"Test has no package declaration: {path}")
        for found in re.finditer(r"^(?:internal\s+)?class\s+(\w+Test)\b", content, re.MULTILINE):
            test_classes.append(package.group(1) + "." + found.group(1))
    if not test_classes:
        raise SystemExit("No JUnit test classes found")

    runtime = os.pathsep.join([str(classes), classpath, str(compiler / "lib/*")])
    result = subprocess.run([java, "-cp", runtime, "org.junit.runner.JUnitCore", *test_classes],
                            env=env, text=True, stdout=subprocess.PIPE, stderr=subprocess.STDOUT)
    print(result.stdout, end="")
    (OUT / "junit-output.txt").write_text(result.stdout, encoding="utf-8")
    (OUT / "scope.txt").write_text(
        "Actual Android-free production helpers + JUnit tests only. Not a complete app, Android Bitmap, device, OCR, network/model, APK or signing test.\n"
        + "JDK: " + java + "\n"
        + "Sources:\n" + "\n".join(str(path.relative_to(ROOT)) for path in sources)
        + "\nTests:\n" + "\n".join(str(path.relative_to(ROOT)) for path in tests) + "\n",
        encoding="utf-8",
    )
    return result.returncode


if __name__ == "__main__":
    raise SystemExit(main())
