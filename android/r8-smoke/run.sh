#!/bin/bash
# The runtime smoke of the minified library: it compiles the harness, minifies it together with
# the library and the dependencies that an app carries, with the consumer rules of the android
# module, and runs it against a light wallet server. Rules that drop something the library needs
# at runtime fail here, in the build, instead of in the app of a consumer.
#
#   ./run.sh <the jar of the library>
#
# The environment: MONERO_C_LIBRARY is the library of monero-c to load, LWS_URI is the light
# wallet server (http://127.0.0.1:8443 by default), MONERO_C_TEST_DAEMON_URI is the regtest node
# that mines (http://127.0.0.1:18081 by default).
set -euo pipefail
cd "$(dirname "$0")"

if [ $# -ne 1 ] || [ ! -f "$1" ]; then
  echo "usage: $0 <the jar of the library>" >&2
  exit 1
fi
LIB_JAR="$(cd "$(dirname "$1")" && pwd)/$(basename "$1")"
if [ -z "${MONERO_C_LIBRARY:-}" ]; then
  echo "MONERO_C_LIBRARY is not set" >&2
  exit 1
fi
JAVA_HOME="${JAVA_HOME:-$(java -XshowSettings:properties -version 2>&1 | awk '/java.home/ {print $3}')}"
JAVA="$JAVA_HOME/bin/java"

# everything the smoke downloads is pinned, so that the same tree builds the same minified jar
WORK=build
mkdir -p "$WORK"
download() {
  if [ ! -f "$WORK/$2" ]; then
    # the retry rides out a rate limit of the repository that serves the file
    curl -fsSL --retry 5 --retry-delay 5 -o "$WORK/$2" "$1"
  fi
}
MVN=https://repo1.maven.org/maven2
download $MVN/org/jetbrains/kotlin/kotlin-compiler-embeddable/2.1.20/kotlin-compiler-embeddable-2.1.20.jar kotlin-compiler.jar
download $MVN/org/jetbrains/kotlin/kotlin-stdlib/2.1.20/kotlin-stdlib-2.1.20.jar kotlin-stdlib.jar
download $MVN/org/jetbrains/kotlinx/kotlinx-coroutines-core-jvm/1.10.2/kotlinx-coroutines-core-jvm-1.10.2.jar kotlinx-coroutines.jar
download $MVN/org/jetbrains/intellij/deps/trove4j/1.0.20200330/trove4j-1.0.20200330.jar trove4j.jar
download $MVN/org/jetbrains/annotations/13.0/annotations-13.0.jar annotations.jar
download $MVN/net/java/dev/jna/jna/5.15.0/jna-5.15.0.jar jna.jar
download $MVN/com/fasterxml/jackson/core/jackson-core/2.17.2/jackson-core-2.17.2.jar jackson-core.jar
download $MVN/com/fasterxml/jackson/core/jackson-annotations/2.17.2/jackson-annotations-2.17.2.jar jackson-annotations.jar
download $MVN/com/fasterxml/jackson/core/jackson-databind/2.17.2/jackson-databind-2.17.2.jar jackson-databind.jar
download https://dl.google.com/android/maven2/com/android/tools/r8/8.7.18/r8-8.7.18.jar r8.jar

# every download answers one hash, so that the same tree builds the same minified jar
cd "$WORK"
sha256sum -c - <<'SUMS'
c54a00718c8c0e3ee858bf42771c7f401c5e3c1738861e18e9536371042fa1b3  kotlin-compiler.jar
1bcc74e8ce84e2c25eaafde10f1248349cce3062b6e36978cbeec610db1e930a  kotlin-stdlib.jar
5ca175b38df331fd64155b35cd8cae1251fa9ee369709b36d42e0a288ccce3fd  kotlinx-coroutines.jar
c5fd725bffab51846bf3c77db1383c60aaaebfe1b7fe2f00d23fe1b7df0a439d  trove4j.jar
ace2a10dc8e2d5fd34925ecac03e4988b2c0f851650c94b8cef49ba1bd111478  annotations.jar
a564158d28ab5127fc6a958028ed54279fe0999662c46425b6a3b09a2a52094d  jna.jar
721a189241dab0525d9e858e5cb604d3ecc0ede081e2de77d6f34fa5779a5b46  jackson-core.jar
873a606e23507969f9bbbea939d5e19274a88775ea5a169ba7e2d795aa5156e1  jackson-annotations.jar
c04993f33c0f845342653784f14f38373d005280e6359db5f808701cfae73c0c  jackson-databind.jar
58366f77067207c39a17d469de7b05701d2877212a9c55201bcb0af43e59e903  r8.jar
SUMS
cd ..

DEPS="$WORK/kotlin-stdlib.jar:$WORK/jna.jar:$WORK/jackson-core.jar:$WORK/jackson-annotations.jar:$WORK/jackson-databind.jar"

# the harness, compiled against the library the way an app is
rm -rf "$WORK/harness-classes" "$WORK/harness.jar"
"$JAVA" -cp "$WORK/kotlin-compiler.jar:$WORK/kotlin-stdlib.jar:$WORK/kotlinx-coroutines.jar:$WORK/trove4j.jar:$WORK/annotations.jar" \
  org.jetbrains.kotlin.cli.jvm.K2JVMCompiler -no-stdlib -cp "$LIB_JAR:$DEPS" -d "$WORK/harness-classes" SmokeMain.kt
(cd "$WORK/harness-classes" && "$JAVA_HOME/bin/jar" cf "../harness.jar" .)

# the rules of the smoke: the consumer rules of the module, plus the entry point of the harness
cat ../consumer-rules.pro > "$WORK/smoke-rules.pro"
cat >> "$WORK/smoke-rules.pro" <<'RULES'
-keep class SmokeMain { public static void main(java.lang.String[]); }
-dontwarn org.jetbrains.annotations.**
RULES

# the minified jar: the harness, the library, and the dependencies, the way an app that turns on
# minification carries them
rm -f "$WORK/smoke.jar"
"$JAVA" -cp "$WORK/r8.jar" com.android.tools.r8.R8 --classfile --release \
  --output "$WORK/smoke.jar" --lib "$JAVA_HOME" --pg-conf "$WORK/smoke-rules.pro" \
  "$WORK/harness.jar" "$LIB_JAR" "$WORK/kotlin-stdlib.jar" "$WORK/jna.jar" \
  "$WORK/jackson-core.jar" "$WORK/jackson-annotations.jar" "$WORK/jackson-databind.jar"

"$JAVA" -cp "$WORK/smoke.jar" SmokeMain
