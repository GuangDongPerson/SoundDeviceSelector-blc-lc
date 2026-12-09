"""Build a throw-away copy of the plugin under a different package name.

Why: the payload puts each plugin jar on the *bootstrap* class path, and a class name that is
already loaded can never be replaced in a running JVM. The client under test is running, so a fixed
build cannot be injected into it — only a build with fresh class names can be. Everything except the
package name is identical, so this exercises the real path on the live client: define the library
into the game loader, bind to the client's SoundManager, register /snd, open a named endpoint.

Usage: python test/live_probe.py
"""
import glob
import json
import os
import re
import shutil
import sys
import zipfile

HERE = os.path.dirname(os.path.abspath(__file__))
PROJECT = os.path.abspath(os.path.join(HERE, ".."))
sys.path.insert(0, PROJECT)

import build as B  # noqa: E402  (PROJECT has to be importable first)

ALT = os.path.join(PROJECT, "build", "alt")
OLD = "com.daoke.snddev"
SUFFIX = sys.argv[1] if len(sys.argv) > 1 else "1"
NEW = "com.daoke.probe" + SUFFIX
ALT_PACKAGE = NEW.replace(".", "/")
PLUGIN_ID = "sound-device-live" + SUFFIX


def copy_source(kind):
    src = os.path.join(PROJECT, "src", kind, "java", "com", "daoke", "snddev")
    dst = os.path.join(ALT, "src", kind, *NEW.split("."))
    for path in glob.glob(os.path.join(src, "**", "*.java"), recursive=True):
        rel = os.path.relpath(path, src)
        target = os.path.join(dst, rel)
        os.makedirs(os.path.dirname(target), exist_ok=True)
        with open(path, encoding="utf-8") as handle:
            text = handle.read().replace(OLD, NEW)
        with open(target, "w", encoding="utf-8", newline="\n") as handle:
            handle.write(text)
    return dst


def repackage(path, package):
    with open(path, encoding="utf-8") as handle:
        text = handle.read()
    if not text:
        raise SystemExit("generated file is empty: " + path)
    text = re.sub(r"^package [\w.]+;", "package " + package + ";", text, count=1)
    with open(path, "w", encoding="utf-8", newline="\n") as handle:
        handle.write(text)


def main():
    shutil.rmtree(ALT, ignore_errors=True)
    os.makedirs(ALT)
    agent_src = copy_source("agent")
    lib_src = copy_source("lib")

    B.PACKAGE = ALT_PACKAGE
    B.LIB_PACKAGE = ALT_PACKAGE + "/library"
    B.GEN = os.path.join(ALT, "gen")
    B.CLASSES = os.path.join(ALT, "classes")
    B.LIB_CLASSES = os.path.join(ALT, "lib-classes")
    os.makedirs(os.path.join(B.GEN, *ALT_PACKAGE.split("/")), exist_ok=True)

    javac = os.path.join(B.java_home(), "bin", "javac.exe")
    core = B.core_classes()
    jars = B.compile_only_jars()

    B.run_javac(javac, B.java_sources(lib_src), jars + [core], B.LIB_CLASSES,
                sourcepath=os.path.join(ALT, "src", "agent"))
    lib_bytes = B.generate_lib_bytes(
        os.path.join(B.LIB_CLASSES, *ALT_PACKAGE.split("/"), "library"))
    repackage(lib_bytes, NEW)

    en_rows = B.read_properties(os.path.join(PROJECT, "src", "lang", "en.properties"))
    zh_rows = B.read_properties(os.path.join(PROJECT, "src", "lang", "zh_CN.properties"))
    builtin = B.generate_builtin(en_rows, zh_rows)
    repackage(builtin, NEW)

    B.run_javac(javac, B.java_sources(agent_src) + [builtin, lib_bytes], [core], B.CLASSES)

    descriptor = json.load(open(os.path.join(PROJECT, "plugin.json"), encoding="utf-8"))
    descriptor["id"] = PLUGIN_ID
    descriptor["name"] = "Sound Device Selector (live probe)"
    descriptor["entry"] = NEW + ".SoundDeviceAgent"
    descriptor.pop("settings", None)
    descriptor["configSource"] = "none"

    out = os.path.join(ALT, PLUGIN_ID + ".jar")
    with zipfile.ZipFile(out, "w", zipfile.ZIP_DEFLATED) as jar:
        jar.writestr("META-INF/MANIFEST.MF",
                     "Manifest-Version: 1.0\r\nAgent-Class: " + NEW + ".SoundDeviceAgent\r\n\r\n")
        jar.writestr("plugin.json", json.dumps(descriptor, ensure_ascii=False, indent=2))
        for name in ("en.properties", "zh_CN.properties"):
            jar.write(os.path.join(PROJECT, "src", "lang", name), "lang/" + name)
        for base, _, files in os.walk(B.CLASSES):
            for name in sorted(files):
                if name.endswith(".class"):
                    full = os.path.join(base, name)
                    jar.write(full, os.path.relpath(full, B.CLASSES).replace(os.sep, "/"))
    print("built", out, os.path.getsize(out), "bytes")


if __name__ == "__main__":
    main()
