#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-only
# Added 2026-12-02. Standalone tests, NOT a complete Android app build.
"""Compile actual continuity Kotlin sources against real Android/JUnit jars."""
import hashlib
import os
from pathlib import Path
import re
import shutil
import subprocess
import urllib.request
import zipfile

ROOT = Path(__file__).resolve().parents[1]
OUT = ROOT / 'build/continuity-jvm'
CACHE = OUT / 'dependencies'
CACHE.mkdir(parents=True, exist_ok=True)

# Versions/checksums pinned; binaries are not committed or repackaged as app dependencies.
ARTIFACTS = {
    'junit.jar': ('junit/junit/4.13.2/junit-4.13.2.jar', '8e495b634469d64fb8acfa3495a065cbacc8a0fff55ce1e31007be4c16dc57d3'),
    'hamcrest.jar': ('org/hamcrest/hamcrest-core/1.3/hamcrest-core-1.3.jar', '66fdef91e9739348df7a096aa384a5685f4e875584cce89386a7a47251c4d8e9'),
    'json.jar': ('org/json/json/20231013/json-20231013.jar', '0f18192df289114e17aa1a0d0a7f8372cc9f5c7e4f7e39adcf8906fe714fa7d3'),
    'android.jar': ('com/google/android/android/4.1.1.4/android-4.1.1.4.jar', '84072541cbb711eff89f7277100ff854929a446dba7ceb1b195c340e0b4fd3cb'),
}


def download(url, destination, expected):
    if not destination.is_file() or hashlib.sha256(destination.read_bytes()).hexdigest() != expected:
        # A first CDN request may transiently return 404/5xx. Retry downloads,
        # never a checksum mismatch; curl owns bounded backoff inside this script.
        temporary = destination.with_suffix(destination.suffix + '.part')
        subprocess.run(['curl', '--fail', '--location', '--silent', '--show-error',
                        '--retry', '4', '--retry-all-errors', '--retry-delay', '2',
                        '--max-time', '120', url, '-o', str(temporary)], check=True)
        data = temporary.read_bytes()
        if hashlib.sha256(data).hexdigest() != expected:
            temporary.unlink()
            raise SystemExit(f'Checksum mismatch: {destination.name}')
        temporary.replace(destination)
    return destination


for name, (path, digest) in ARTIFACTS.items():
    download('https://repo.maven.apache.org/maven2/' + path, CACHE / name, digest)
compiler_zip = download(
    'https://github.com/JetBrains/kotlin/releases/download/v2.1.0/kotlin-compiler-2.1.0.zip',
    CACHE / 'kotlin-compiler-2.1.0.zip',
    'b6698d5728ad8f9edcdd01617d638073191d8a03139cc538a391b4e3759ad297',
)
compiler = CACHE / 'kotlinc'
if not (compiler / 'lib/kotlin-compiler.jar').is_file():
    with zipfile.ZipFile(compiler_zip) as archive:
        archive.extractall(CACHE)
main = ROOT / 'src/android/app/src/main/java/com/openminis/app'
test = ROOT / 'src/android/app/src/test/java/com/openminis/app'
sources = sorted((main / 'continuity').glob('*.kt'))
tests = sorted((test / 'continuity').glob('*.kt'))
# Only explicitly standalone helpers: do not silently compile the huge Android UI with stubs.
for name in ('NativeContinuityPolicy', 'NativeContinuityResponsePolicy'):
    sources += sorted((main / 'ui/chat').glob(name + '.kt'))
    tests += sorted((test / 'ui/chat').glob(name + 'Test.kt'))
if not sources or not tests:
    raise SystemExit('Missing real native continuity sources or JUnit tests')
classes = OUT / 'classes'
if classes.exists():
    shutil.rmtree(classes)
classes.mkdir()
classpath = os.pathsep.join(str(CACHE / name) for name in ARTIFACTS)
java = shutil.which('java')
if not java:
    raise SystemExit('JDK 17+ is required')
# Compiler main avoids executable-bit differences when unpacking the official ZIP.
subprocess.run([java, '-cp', str(compiler / 'lib/*'), 'org.jetbrains.kotlin.cli.jvm.K2JVMCompiler',
                '-kotlin-home', str(compiler), '-jvm-target', '17', '-cp', classpath,
                '-d', str(classes), *map(str, sources + tests)], check=True)
test_classes = []
for path in tests:
    content = path.read_text()
    package = re.search(r'^package\s+([\w.]+)', content, re.M)
    # Tests are ordinary JUnit classes; helper types are not launched as suites.
    for found in re.finditer(r'^(?:internal\s+)?class\s+(\w+Test)\b', content, re.M):
        test_classes.append(package.group(1) + '.' + found.group(1))
if not test_classes:
    raise SystemExit('No native JUnit test classes found')
runtime = os.pathsep.join([str(classes), classpath, str(compiler / 'lib/*')])
result = subprocess.run([java, '-cp', runtime, 'org.junit.runner.JUnitCore', *test_classes],
                        text=True, stdout=subprocess.PIPE, stderr=subprocess.STDOUT)
print(result.stdout)
(OUT / 'junit-output.txt').write_text(result.stdout)
(OUT / 'scope.txt').write_text('Standalone continuity Kotlin + SharedPreferences contract tests. '
                             'Not a complete app compile, APK build or device test.\n' +
                             '\n'.join(str(p.relative_to(ROOT)) for p in sources + tests) + '\n')
raise SystemExit(result.returncode)
