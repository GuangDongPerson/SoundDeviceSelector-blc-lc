#!/usr/bin/env python3
"""Build Sound Device Selector.

Produces dist/SoundDeviceSelector-<version>.jar:

  plugin.json                  descriptor (root, UTF-8, no BOM)
  com/daoke/snddev/*.class     bootstrap-loaded plugin
  lang/en.properties           language packs
  lang/zh_CN.properties

The library class is not a jar entry. DeviceLibrary extends paulscode's
LibraryLWJGLOpenAL, which lives on the game classpath. Were it a normal class
entry, the bootstrap loader would find it first (the jar is appended to the boot
search path) and fail to link its superclass. Its bytes are therefore compiled
into DeviceLibraryBytes and defined into the game's loader at runtime.

Compile-only inputs are never copied into the jar: BridgeTap core, paulscode,
LWJGL. See .gitignore for the local libs/ cache.
"""
import glob
import json
import os
import re
import shutil
import struct
import subprocess
import sys
import zipfile

HERE = os.path.dirname(os.path.abspath(__file__))
ROOT = os.path.abspath(os.path.join(HERE, "..", ".."))
BUILD = os.path.join(HERE, "build")
DIST = os.path.join(HERE, "dist")
GEN = os.path.join(BUILD, "gen")
CLASSES = os.path.join(BUILD, "classes")
LIB_CLASSES = os.path.join(BUILD, "lib-classes")
LIBS = os.path.join(HERE, "libs")

PACKAGE = "com/daoke/snddev"
LIB_PACKAGE = "com/daoke/snddev/library"


def fail(message):
    print("ERROR: " + message)
    sys.exit(1)


def java_home():
    """A JDK 17+ that can target 8, from the environment or the local tools cache.

    BT_JAVA_HOME first: a machine can have several JDKs, and the one that compiled this plugin is
    not always the one JAVA_HOME points at.
    """
    for name in ("BT_JAVA_HOME", "JAVA_HOME"):
        env = os.environ.get(name)
        if not env:
            continue
        for exe in ("javac.exe", "javac"):
            if os.path.isfile(os.path.join(env, "bin", exe)):
                return env
    candidates = sorted(glob.glob(os.path.join(ROOT, ".tools", "jdk-*")))
    for candidate in candidates:
        for exe in ("javac.exe", "javac"):
            if os.path.isfile(os.path.join(candidate, "bin", exe)):
                return candidate
    fail("no JDK found; set BT_JAVA_HOME, or place one under .tools/jdk-*")


def mc_libraries():
    """The client's libraries directory: the compile-only jars live there.

    BT_MC_LIBRARIES overrides the default because not every launcher keeps its libraries in
    %APPDATA%\\.minecraft (Lunar and multi-instance setups do not), and the build should not care.
    """
    env = os.environ.get("BT_MC_LIBRARIES")
    if env:
        if os.path.isdir(env):
            return env
        fail("BT_MC_LIBRARIES is not a directory: " + env)
    appdata = os.environ.get("APPDATA")
    if not appdata:
        fail("APPDATA is not set; set BT_MC_LIBRARIES to the client's libraries directory")
    return os.path.join(appdata, ".minecraft", "libraries")


def find_jar(pattern):
    matches = sorted(glob.glob(pattern))
    if not matches:
        fail("missing compile-only jar: " + pattern)
    return matches[-1]


def compile_only_jars():
    libs = mc_libraries()
    return [
        find_jar(os.path.join(libs, "com", "paulscode", "soundsystem", "*", "soundsystem-*.jar")),
        find_jar(os.path.join(libs, "com", "paulscode", "librarylwjglopenal", "*",
                              "librarylwjglopenal-*.jar")),
        find_jar(os.path.join(libs, "org", "lwjgl", "lwjgl", "lwjgl", "*", "lwjgl-*.jar")),
    ]


def core_classes():
    """The BridgeTap core the plugin compiles against (chat API, logging).

    BT_CORE takes either the core's class output directory or the packaged agent jar, so a clone of
    this repository can point at whatever it has instead of reproducing the launcher's layout.
    """
    env = os.environ.get("BT_CORE")
    if env:
        if os.path.isdir(env) and os.path.isdir(os.path.join(env, "com", "bridger", "compat", "chat")):
            return env
        if os.path.isfile(env):
            return env
        fail("BT_CORE is neither core classes nor a jar: " + env)
    direct = os.path.join(ROOT, "BridgeTap-Compat", "core", "build", "classes", "java", "main")
    if os.path.isdir(os.path.join(direct, "com", "bridger", "compat", "chat")):
        return direct
    jars = sorted(glob.glob(os.path.join(ROOT, "Xelun-Launcher-Rust", "vendor", "launcher",
                                         "bridgetap-agent-*.jar")))
    if not jars:
        fail("BridgeTap core classes not found (build BridgeTap-Compat first)")
    return jars[-1]


# --------------------------------------------------------------------------- lang

def read_properties(path):
    rows = []
    with open(path, "r", encoding="utf-8") as handle:
        for raw in handle:
            line = raw.rstrip("\n").rstrip("\r")
            if not line.strip() or line.lstrip().startswith(("#", "!")):
                continue
            key, value = split_property(line)
            if key:
                rows.append((key, value))
    return rows


def split_property(line):
    escaped = False
    for i, ch in enumerate(line):
        if escaped:
            escaped = False
            continue
        if ch == "\\":
            escaped = True
            continue
        if ch in "=:":
            return unescape(line[:i].strip()), unescape(line[i + 1:].strip())
        if ch.isspace():
            return unescape(line[:i].strip()), unescape(line[i:].strip())
    return unescape(line.strip()), ""


def unescape(text):
    out = []
    i = 0
    while i < len(text):
        ch = text[i]
        if ch != "\\" or i + 1 >= len(text):
            out.append(ch)
            i += 1
            continue
        nxt = text[i + 1]
        if nxt == "u" and i + 5 < len(text):
            out.append(chr(int(text[i + 2:i + 6], 16)))
            i += 6
        elif nxt == "n":
            out.append("\n")
            i += 2
        elif nxt == "t":
            out.append("\t")
            i += 2
        else:
            out.append(nxt)
            i += 2
    return "".join(out)


def java_literal(text):
    out = []
    for ch in text:
        code = ord(ch)
        if ch == "\\":
            out.append("\\\\")
        elif ch == '"':
            out.append('\\"')
        elif 0x20 <= code <= 0x7E:
            out.append(ch)
        elif code <= 0xFFFF:
            out.append("\\u%04x" % code)
        else:
            out.append("\\u%04x" % code)
    return '"' + "".join(out) + '"'


KEY_PATTERN = re.compile(r"^[a-z0-9]+(?:[._-][a-z0-9]+)*$")


def check_lang_rows(code, rows):
    """§10.3 rule 1: keys are lowercase ASCII, dot separated, no camelCase.

    Enforced here rather than by eye because it has already gone wrong once — `chat.entryCurrent`
    survived a whole release and only the spec's naming rule would have caught it.
    """
    seen = set()
    problems = []
    for key, value in rows:
        if key in seen:
            problems.append("duplicate key: " + key)
        seen.add(key)
        if not KEY_PATTERN.match(key):
            problems.append("key is not lowercase dot-separated: " + key)
        if not value.strip():
            problems.append("empty value: " + key)
    if problems:
        fail("%s.properties: %s" % (code, "; ".join(problems)))


def generate_lib_bytes(package_dir):
    """Compile the library's class files into the agent as byte-array literals.

    A jar resource does not work here: the payload puts plugin jars on the *bootstrap* class path,
    and in the live client `getResourceAsStream` returned null while classes loaded fine — the exact
    failure the spec records for the language packs (§10.1).

    Every class in the package is carried, not just the outer one: `DeviceLibrary` has a private
    `Entry` holder, and shipping only the outer class produced
    `NoClassDefFoundError: DeviceLibrary$Entry` the first time a device was listed.

    Bytes are emitted as octal escapes, never `\\uXXXX`: unicode escapes are rewritten before
    lexing, so a 0x0A byte would end the literal itself.
    """
    names = []
    chunks = []
    lengths = []
    for path in sorted(glob.glob(os.path.join(package_dir, "*.class"))):
        data = open(path, "rb").read()
        names.append(LIB_PACKAGE + "/" + os.path.basename(path))
        lengths.append(len(data))
        parts = []
        for start in range(0, len(data), 6000):
            out = []
            for value in data[start:start + 6000]:
                if value == 0x22:
                    out.append('\\"')
                elif value == 0x5C:
                    out.append('\\\\')
                elif 0x20 <= value <= 0x7E:
                    out.append(chr(value))
                else:
                    out.append("\\%03o" % value)
            parts.append('         "' + "".join(out) + '",')
        chunks.append("      {\n" + "\n".join(parts) + "\n      },")

    source = (
        "package com.daoke.snddev;\n\n"
        "// Generated by build.py from the compiled library package. Do not edit.\n"
        "final class DeviceLibraryBytes {\n"
        "   private static final String[] NAMES = {%s};\n"
        "   private static final int[] LENGTHS = {%s};\n"
        "   private static final String[][] CHUNKS = {\n%s\n   };\n\n"
        "   private DeviceLibraryBytes() {\n   }\n\n"
        "   static int count() {\n      return NAMES.length;\n   }\n\n"
        "   static String name(int index) {\n      return NAMES[index];\n   }\n\n"
        "   static byte[] bytes(int index) {\n"
        "      byte[] out = new byte[LENGTHS[index]];\n"
        "      int at = 0;\n"
        "      for (String chunk : CHUNKS[index]) {\n"
        "         byte[] part = chunk.getBytes(java.nio.charset.StandardCharsets.ISO_8859_1);\n"
        "         System.arraycopy(part, 0, out, at, part.length);\n"
        "         at += part.length;\n"
        "      }\n"
        "      return out;\n"
        "   }\n"
        "}\n"
    ) % (
        ", ".join('"' + name + '"' for name in names),
        ", ".join(str(n) for n in lengths),
        "\n".join(chunks),
    )
    path = os.path.join(GEN, PACKAGE, "DeviceLibraryBytes.java")
    with open(path, "w", encoding="utf-8", newline="\n") as handle:
        handle.write(source)
    return path


def generate_builtin(en_rows, zh_rows):
    os.makedirs(os.path.join(GEN, PACKAGE), exist_ok=True)
    path = os.path.join(GEN, PACKAGE, "BuiltinLang.java")
    with open(path, "w", encoding="utf-8", newline="\n") as handle:
        handle.write("package com.daoke.snddev;\n\n")
        handle.write("// Generated by build.py from src/lang/*.properties. Do not edit.\n")
        handle.write("final class BuiltinLang {\n")
        for name, rows in (("EN", en_rows), ("ZH", zh_rows)):
            handle.write("   static final String[][] %s = {\n" % name)
            for key, value in rows:
                handle.write("      {%s, %s},\n" % (java_literal(key), java_literal(value)))
            handle.write("   };\n")
        handle.write("\n   private BuiltinLang() {\n   }\n}\n")
    return path


# --------------------------------------------------------------------------- javac

def run_javac(javac, sources, classpath, out_dir, encoding="UTF-8", sourcepath=None):
    os.makedirs(out_dir, exist_ok=True)
    # -J-Duser.language pins the diagnostics to English so they stay readable in a GBK console.
    args = [javac, "-J-Duser.language=en", "-J-Duser.country=US",
            "--release", "8", "-encoding", encoding, "-nowarn",
            "-d", out_dir, "-cp", os.pathsep.join(classpath)]
    if sourcepath:
        args += ["-sourcepath", sourcepath]
    args += sources
    # javac writes its diagnostics in the console code page, not UTF-8: decoding as UTF-8 would
    # turn a compile error into a UnicodeDecodeError from the reader thread.
    result = subprocess.run(args, capture_output=True)
    stdout = result.stdout.decode("utf-8", "replace")
    stderr = result.stderr.decode("utf-8", "replace")
    if result.returncode != 0:
        print(stdout)
        print(stderr)
        fail("javac failed")
    if stderr.strip():
        print(stderr.strip())


def java_sources(root):
    out = []
    for base, _, files in os.walk(root):
        for name in files:
            if name.endswith(".java"):
                out.append(os.path.join(base, name))
    return sorted(out)


# --------------------------------------------------------------------------- jar

def class_major(data):
    if len(data) < 8 or data[:4] != b"\xca\xfe\xba\xbe":
        return None
    return struct.unpack(">H", data[6:8])[0]


def descriptor_java_version(descriptor):
    """v2.2 §3.4: a missing or non-positive-integer javaVersion degrades to Java 8.

    It is a release recommendation, not an import gate. Keep the build usable for legacy
    descriptors instead of making json.load/verify fail on an optional field.
    """
    value = descriptor.get("javaVersion")
    if isinstance(value, bool) or not isinstance(value, (int, float)):
        return 8
    if value <= 0 or int(value) != value:
        return 8
    return int(value)


def manifest_value(text, name):
    """Read a MANIFEST.MF attribute, including its single-space continuation lines."""
    unfolded = re.sub(r"\r?\n[ \t]", "", text)
    for line in re.split(r"\r?\n", unfolded):
        key, sep, value = line.partition(":")
        if sep and key.strip().lower() == name.lower():
            return value.strip()
    return None


def build_jar(version, builtin_source):
    manifest = (
        "Manifest-Version: 1.0\r\n"
        "Implementation-Title: Sound Device Selector\r\n"
        "Implementation-Version: %s\r\n"
        "Agent-Class: com.daoke.snddev.SoundDeviceAgent\r\n"
        "Created-By: sound-device build.py\r\n"
        "\r\n" % version
    )
    out = os.path.join(DIST, "SoundDeviceSelector-%s.jar" % version)
    os.makedirs(DIST, exist_ok=True)
    if os.path.exists(out):
        os.remove(out)

    embedded = os.path.join(CLASSES, PACKAGE.replace("/", os.sep), "DeviceLibraryBytes.class")
    if not os.path.isfile(embedded):
        fail("DeviceLibraryBytes.class was not generated")

    with zipfile.ZipFile(out, "w", zipfile.ZIP_DEFLATED) as jar:
        jar.writestr("META-INF/MANIFEST.MF", manifest)
        jar.write(os.path.join(HERE, "plugin.json"), "plugin.json")
        for name in ("en.properties", "zh_CN.properties"):
            jar.write(os.path.join(HERE, "src", "lang", name), "lang/" + name)
        for base, _, files in os.walk(CLASSES):
            for name in files:
                if not name.endswith(".class"):
                    continue
                full = os.path.join(base, name)
                rel = os.path.relpath(full, CLASSES).replace(os.sep, "/")
                if rel.startswith("com/bridger/"):
                    fail("core class leaked into the jar: " + rel)
                jar.write(full, rel)
    return out


def verify(jar_path, declared_java):
    # JVM class major = JDK feature version + 44 (8 -> 52, 17 -> 61, 21 -> 65).
    limit = declared_java + 44
    problems = []
    found_lib = False
    with zipfile.ZipFile(jar_path) as jar:
        names = jar.namelist()
        if "plugin.json" not in names:
            problems.append("plugin.json is not at the jar root")
        if any(name.startswith("com/bridger/") for name in names):
            problems.append("jar contains com/bridger/ entries")
        if any(name == "module-info.class" for name in names):
            problems.append("jar contains module-info.class")
        for name in names:
            if name.endswith(".class"):
                major = class_major(jar.read(name))
                if major is None:
                    problems.append("not a class file: " + name)
                elif major > limit:
                    problems.append("%s is major %d (> %d)" % (name, major, limit))
            if name.endswith("DeviceLibraryBytes.class"):
                found_lib = True
        descriptor = json.loads(jar.read("plugin.json").decode("utf-8"))
        for field in ("name", "version"):
            if field not in descriptor:
                problems.append("descriptor missing " + field)
        entry = descriptor.get("entry")
        if entry != "com.daoke.snddev.SoundDeviceAgent":
            problems.append("unexpected entry class")
        elif entry.replace(".", "/") + ".class" not in names:
            # §13.2 #2: an Agent-Class that is not in the jar is the most common attach failure.
            problems.append("entry class is not in the jar: " + entry)
        manifest_name = "META-INF/MANIFEST.MF"
        if manifest_name in names:
            manifest = jar.read(manifest_name).decode("utf-8", "replace")
            for attr in ("Agent-Class", "Premain-Class"):
                target = manifest_value(manifest, attr)
                if target:
                    target_class = target.split()[0].replace(".", "/") + ".class"
                    if target_class not in names:
                        problems.append("%s points at a missing class: %s" % (attr, target))
        problems.extend(descriptor_problems(descriptor))
        if len(names) != len(set(names)):
            problems.append("duplicate jar entries")
    if not found_lib:
        problems.append("DeviceLibraryBytes.class is missing: the library cannot be defined")
    if problems:
        fail("verification failed:\n  - " + "\n  - ".join(problems))
    return len(names)


def descriptor_problems(descriptor):
    """The shape rules §3.2 / §4.2 / §12.4 make the launcher enforce, checked here instead.

    A descriptor that fails them does not break the plugin — the launcher drops the offending field
    or the whole `settings` array — but it silently loses the setting it was meant to declare, which
    is exactly the kind of failure nobody notices until a user complains the option is missing.
    """
    problems = []
    settings = descriptor.get("settings")
    if settings is not None:
        if not isinstance(settings, list):
            problems.append("settings is not an array")
        else:
            seen = set()
            for item in settings:
                if not isinstance(item, dict):
                    problems.append("settings entry is not an object")
                    continue
                key = item.get("key")
                if not isinstance(key, str) or not key:
                    problems.append("settings entry without a key")
                    continue
                if key in seen:
                    problems.append("duplicate settings key: " + key)
                seen.add(key)
                if item.get("type") not in ("switch", "number", "text", "select"):
                    problems.append("settings %s has an unknown type" % key)
                if item.get("type") == "select" and not item.get("options"):
                    problems.append("settings %s is a select with no options" % key)
                if item.get("type") == "text" and item.get("maxLength", 0) > 200:
                    problems.append("settings %s maxLength above the 200 cap" % key)
    description = descriptor.get("description")
    if isinstance(description, dict):
        for locale in ("zh-CN", "en"):
            if not isinstance(description.get(locale), str) or not description[locale].strip():
                problems.append("description.%s is missing or empty" % locale)
    requires = descriptor.get("requires")
    if requires is not None:
        if not isinstance(requires, dict):
            problems.append("requires is not an object")
        else:
            for level in ("required", "recommended"):
                block = requires.get(level)
                if block is None:
                    continue
                if not isinstance(block, dict):
                    problems.append("requires.%s is not an object" % level)
                    continue
                for plugin_id, constraint in block.items():
                    if not isinstance(plugin_id, str) or not plugin_id:
                        problems.append("requires.%s has a non-string id" % level)
                    if not isinstance(constraint, str):
                        problems.append("requires.%s.%s constraint is not a string"
                                        % (level, plugin_id))
    if "depends" in descriptor:
        problems.append("depends is a retired field; use requires")
    return problems


def main():
    descriptor = json.load(open(os.path.join(HERE, "plugin.json"), encoding="utf-8"))
    version = descriptor["version"]
    declared_java = descriptor_java_version(descriptor)

    for path in (BUILD, DIST):
        shutil.rmtree(path, ignore_errors=True)
    os.makedirs(GEN, exist_ok=True)

    en_rows = read_properties(os.path.join(HERE, "src", "lang", "en.properties"))
    zh_rows = read_properties(os.path.join(HERE, "src", "lang", "zh_CN.properties"))
    if {k for k, _ in en_rows} != {k for k, _ in zh_rows}:
        fail("lang key sets differ between en and zh_CN")
    check_lang_rows("en", en_rows)
    check_lang_rows("zh_CN", zh_rows)
    builtin = generate_builtin(en_rows, zh_rows)

    jdk = java_home()
    javac = os.path.join(jdk, "bin", "javac.exe")
    if not os.path.isfile(javac):
        javac = os.path.join(jdk, "bin", "javac")

    core = core_classes()
    jars = compile_only_jars()

    # The library extends a paulscode class and calls back into DeviceState, so it needs the game's
    # jars plus the agent sources. Compiling agent classes first is not an option: the agent needs the
    # library bytes, and the library needs a class the agent compiles. Source path breaks the circle.
    run_javac(javac, java_sources(os.path.join(HERE, "src", "lib", "java")),
              jars + [core], LIB_CLASSES, sourcepath=os.path.join(HERE, "src", "agent", "java"))
    lib_bytes = generate_lib_bytes(os.path.join(LIB_CLASSES, LIB_PACKAGE.replace("/", os.sep)))
    run_javac(javac, java_sources(os.path.join(HERE, "src", "agent", "java"))
              + [builtin, lib_bytes], [core], CLASSES)

    jar_path = build_jar(version, builtin)
    entries = verify(jar_path, declared_java)
    print("built %s (%d entries, %d bytes)" % (jar_path, entries, os.path.getsize(jar_path)))
    print("  core:      " + core)
    for jar in jars:
        print("  compile:   " + os.path.basename(jar))


if __name__ == "__main__":
    main()
