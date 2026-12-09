#!/usr/bin/env python3
"""Offline harness: chat command + real paulscode playback on a named endpoint.

Run from anywhere: python test/run.py  (after python build.py)

Needs the game's compile-only jars and an OpenAL native. Both are located through the environment,
with the default layout of a stock Minecraft install as the fallback:

  BT_JAVA_HOME      JDK 17+ (falls back to JAVA_HOME, then <repo>/../../.tools/jdk-*)
  BT_MC_LIBRARIES   the client's libraries directory (falls back to %APPDATA%/.minecraft/libraries)
  BT_CORE           BridgeTap core classes or agent jar (falls back to the sibling project layout)
  BT_NATIVES        a directory containing OpenAL64.dll (falls back to the Badlion natives folder)
"""
import glob
import math
import os
import struct
import subprocess
import sys
import wave

HERE = os.path.dirname(os.path.abspath(__file__))
PROJECT = os.path.abspath(os.path.join(HERE, ".."))
ROOT = os.path.abspath(os.path.join(PROJECT, "..", ".."))
OUT = os.path.join(HERE, "classes")


def tool(jdk, name):
    for exe in (name + ".exe", name):
        path = os.path.join(jdk, "bin", exe)
        if os.path.isfile(path):
            return path
    raise SystemExit("no %s in %s" % (name, jdk))


def java_home():
    for name in ("BT_JAVA_HOME", "JAVA_HOME"):
        env = os.environ.get(name)
        if not env:
            continue
        for exe in ("javac.exe", "javac"):
            if os.path.isfile(os.path.join(env, "bin", exe)):
                return env
    for candidate in sorted(glob.glob(os.path.join(ROOT, ".tools", "jdk-*"))):
        for exe in ("javac.exe", "javac"):
            if os.path.isfile(os.path.join(candidate, "bin", exe)):
                return candidate
    raise SystemExit("no JDK found; set BT_JAVA_HOME")


def libraries():
    env = os.environ.get("BT_MC_LIBRARIES")
    if env:
        return env
    appdata = os.environ.get("APPDATA")
    if not appdata:
        raise SystemExit("set BT_MC_LIBRARIES to the client's libraries directory")
    return os.path.join(appdata, ".minecraft", "libraries")


def core_classes():
    env = os.environ.get("BT_CORE")
    if env:
        return env
    direct = os.path.join(ROOT, "BridgeTap-Compat", "core", "build", "classes", "java", "main")
    if os.path.isdir(os.path.join(direct, "com", "bridger", "compat", "chat")):
        return direct
    raise SystemExit("BridgeTap core not found; set BT_CORE to core classes or a bridgetap-agent jar")


def one(pattern):
    matches = sorted(glob.glob(pattern))
    if not matches:
        raise SystemExit("missing: " + pattern)
    return matches[-1]


def main():
    libs = libraries()
    jars = [
        one(os.path.join(libs, "com", "paulscode", "soundsystem", "*", "soundsystem-*.jar")),
        one(os.path.join(libs, "com", "paulscode", "librarylwjglopenal", "*",
                         "librarylwjglopenal-*.jar")),
        one(os.path.join(libs, "com", "paulscode", "codecwav", "*", "codecwav-*.jar")),
        one(os.path.join(libs, "org", "lwjgl", "lwjgl", "lwjgl", "*", "lwjgl-*.jar")),
    ]
    classpath = os.pathsep.join([os.path.join(PROJECT, "build", "classes"), core_classes()] + jars)

    # BT_NATIVES lets the same assertions run against another client's OpenAL (Lunar ships its own),
    # which is the only way to prove the switch path works on its DLL without starting that client.
    natives = os.environ.get("BT_NATIVES")
    if not natives:
        found = sorted(glob.glob(os.path.join(os.environ.get("APPDATA", ""), ".minecraft", "versions",
                                              "BLClient", "*", "1.8.9", "natives")))
        if not found:
            raise SystemExit("no OpenAL natives found; set BT_NATIVES to a folder with OpenAL64.dll")
        natives = found[-1]

    tone = os.path.join(HERE, "tone.wav")
    if not os.path.isfile(tone):
        with wave.open(tone, "wb") as handle:
            handle.setnchannels(1)
            handle.setsampwidth(2)
            handle.setframerate(44100)
            frames = bytearray()
            for i in range(int(44100 * 0.3)):
                value = int(1200 * math.sin(2 * math.pi * 440 * i / 44100))
                frames += struct.pack("<h", value)
            handle.writeframes(bytes(frames))

    jdk = java_home()
    os.makedirs(OUT, exist_ok=True)

    subprocess.run([tool(jdk, "javac"), "-nowarn", "-encoding", "UTF-8", "-cp", classpath,
                    "-d", OUT, os.path.join(HERE, "Harness.java")], check=True)
    # The plugin logs through the core logger, which appends to the BridgeTap agent
    # log and truncates the copy under .minecraft/logs. Both roots are redirected so a
    # test run never touches the real ones.
    env = dict(os.environ)
    env["LOCALAPPDATA"] = os.path.join(HERE, "local")
    env["APPDATA"] = os.path.join(HERE, "appdata")
    result = subprocess.run([tool(jdk, "java"), "-Djava.library.path=" + natives,
                             "-cp", os.pathsep.join([OUT, classpath]), "Harness"],
                            cwd=PROJECT, env=env)
    sys.exit(result.returncode)


if __name__ == "__main__":
    main()
