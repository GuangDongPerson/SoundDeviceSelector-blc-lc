#!/bin/sh
# Runs the follow-the-system probe against the real Windows default endpoint.
# Kept as a file rather than a one-liner: the classpath is long enough that inlining it invites
# shell mangling (a dropped entry shows up as a missing codec, which looks like a code bug).
#
#   python build.py            first, this reads build/classes
#   export BT_JAVA=.../java.exe
#   export BT_MC_LIBRARIES=.../libraries
#   export BT_CORE=.../core classes or a bridgetap-agent jar
#   export BT_NATIVES=.../natives        (a folder containing OpenAL64.dll)
#   sh test/follow.sh 30
set -e
cd "$(dirname "$0")/.."
export JAVA_TOOL_OPTIONS=
# Git Bash rewrites any argument that looks like a Unix path, which turns a Windows classpath
# ("C:/x;D:/y") into "C;\x;D:\...\x" — the jar still resolves, the second one does not, and the
# failure looks like a missing class rather than a mangled argument.
export MSYS_NO_PATHCONV=1
export MSYS2_ARG_CONV_EXCL='*'

: "${BT_JAVA:?set BT_JAVA to a java.exe}"
: "${BT_MC_LIBRARIES:?set BT_MC_LIBRARIES to the client's libraries directory}"
: "${BT_CORE:?set BT_CORE to core classes or a bridgetap-agent jar}"
: "${BT_NATIVES:?set BT_NATIVES to a directory containing OpenAL64.dll}"

# Jar versions differ between installs, so pick the newest match instead of hard-coding one.
jar_in() {
    find "$BT_MC_LIBRARIES" -type f -name "$2" -path "*$1*" 2>/dev/null | sort | tail -1
}

LWJGL=$(jar_in "/org/lwjgl/lwjgl/lwjgl/" "lwjgl-*.jar")
SS=$(jar_in "/paulscode/soundsystem/" "soundsystem-*.jar")
AL=$(jar_in "/paulscode/librarylwjglopenal/" "librarylwjglopenal-*.jar")
WAV=$(jar_in "/paulscode/codecwav/" "codecwav-*.jar")
for jar in "$LWJGL" "$SS" "$AL" "$WAV"; do
    [ -n "$jar" ] || { echo "missing compile-only jar under $BT_MC_LIBRARIES"; exit 1; }
done

# PluginLog delegates to the core logger, which lives in the other project.
CP="test/classes;$LWJGL;build/classes;build/lib-classes;$BT_CORE;$SS;$AL;$WAV"

# Follow.java is the probe, not part of the plugin: compile it here so a fresh clone can run this
# script without a separate step.
JAVAC=$(dirname "$BT_JAVA")/javac.exe
[ -f "$JAVAC" ] || JAVAC=$(dirname "$BT_JAVA")/javac
mkdir -p test/classes
"$JAVAC" -nowarn -encoding UTF-8 -cp "$CP" -d test/classes test/Follow.java

# The probe exits non-zero when it saw no switch, which is the expected result of a short run: without
# this the output would be swallowed by set -e and the run would look like a crash.
set +e
"$BT_JAVA" -Djava.library.path="$BT_NATIVES" -cp "$CP" Follow "$1" > follow.out 2>&1
code=$?
set -e
echo "exit=$code  (3 = no switch observed; flip the default endpoint while it runs)"
tail -40 follow.out
