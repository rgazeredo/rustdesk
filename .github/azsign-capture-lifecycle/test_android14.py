"""Offline regression test. Requires tag 1.4.9 sources and KOTLIN_TEST_CLASSPATH."""
import os
from pathlib import Path
import subprocess
import sys
import tempfile

here = Path(__file__).resolve().parent
base = "6c578292e8ebbbec708b76986ba8c4bc7c509747"
cp = os.environ["KOTLIN_TEST_CLASSPATH"]


def method(source, signature):
    start = source.index(signature)
    depth = 0
    for i in range(source.index("{", start), len(source)):
        depth += (source[i] == "{") - (source[i] == "}")
        if not depth:
            return source[start:i+1]
    raise ValueError(signature)


with tempfile.TemporaryDirectory() as tmp:
    root = Path(tmp)
    app = root / "flutter/android/app"
    kotlin = app / "src/main/kotlin/com/carriez/flutter_hbb"
    kotlin.mkdir(parents=True)
    service = kotlin / "MainService.kt"
    audio = kotlin / "AudioRecordHandle.kt"
    paths = [app / "build.gradle", app / "src/main/AndroidManifest.xml", service, audio]
    for path in paths:
        path.write_bytes(subprocess.check_output(
            ["git", "show", f"{base}:{path.relative_to(root)}"], cwd=here))
    subprocess.run([sys.executable, here / "apply.py", root], check=True)
    original_audio = audio.read_bytes()
    command = [sys.executable, here / "android14.py", root]

    def snapshot():
        return [(p.read_bytes(), p.stat().st_mtime_ns) for p in paths]

    subprocess.run(command, check=True)
    done = snapshot()
    subprocess.run(command, check=True)
    assert done == snapshot(), "second pass wrote files"
    for mixed in (original_audio, done[-1][0].replace(b"return startAudioRecorder()", b"return false", 1)):
        audio.write_bytes(mixed)
        before = snapshot()
        assert subprocess.run(command, capture_output=True).returncode != 0
        assert snapshot() == before, "partial writes"
    print("PASS: no writes on second run, mixed files and partial method rejected", flush=True)

    source = service.read_text()
    # Same playback-audio exclusion as the TV workflow.
    start = source.index("        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {", source.index("fun startCapture()"))
    source = source[:start] + source[source.index("        checkMediaPermission()", start):]
    fixture = (here / "android14_test.kt").read_text()
    for marker, text, signatures in [
        ("// AUDIO", done[-1][0].decode(), ["fun startAudioRecorder()", "private fun releaseRecorder(",
                                          "fun switchToVoiceCall(", "private fun checkAudioReader()"]),
        ("// SERVICE", source, ["private fun voiceCall(", "private fun releaseProjection()",
                                 "fun startCapture()", "private fun startRawVideoRecorder(",
                                 "private fun createOrSetVirtualDisplay(", "fun stopCapture()"]),
    ]:
        fixture = fixture.replace(marker, "\n".join(method(text, s) for s in signatures))
    test = root / "Regression.kt"
    test.write_text(fixture)
    classes = root / "classes"
    subprocess.run(["java", "-cp", cp, "org.jetbrains.kotlin.cli.jvm.K2JVMCompiler", "-no-stdlib",
                    "-no-reflect", "-nowarn", "-classpath", cp, "-d", classes, test], check=True)
    subprocess.run(["java", "-cp", f"{classes}{os.pathsep}{cp}", "RegressionKt"], check=True, timeout=15)
