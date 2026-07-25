#!/bin/sh
# Builds the throwaway socket-probe MIDlet (native-TLS plan, Task 0).
#
# Same pipeline as the app's build.sh - JDK 8 javac at -source/-target 1.3, then
# ProGuard -microedition for the CLDC split-verifier StackMaps - because the E71
# rejects anything else. It is a separate script rather than a flag on build.sh
# so the probe can never end up in a shipped jar: it is diagnostic scaffolding,
# and it asks for a socket permission Noksidian itself does not yet request.
set -e
cd "$(dirname "$0")"
ROOT="$(cd ../.. && pwd)"
JDK="$ROOT/tools/jdk8/bin"
LIB="$ROOT/tools/lib"
BOOT="$LIB/cldcapi11-2.0.4.jar:$LIB/midpapi20-2.0.4.jar"

rm -rf build dist
mkdir -p build/classes build/pre dist

echo "== compiling =="
"$JDK/javac" -source 1.3 -target 1.3 -Xlint:-options -bootclasspath "$BOOT" \
    -d build/classes Probe.java

echo "== preverifying =="
"$JDK/java" -jar "$ROOT/tools/proguard/lib/proguard.jar" \
    -microedition -dontoptimize -dontobfuscate -dontnote -dontwarn \
    -libraryjars "$BOOT" \
    -injars build/classes \
    -outjars build/pre \
    -keep 'public class Probe { *; }' >/dev/null

echo "== packaging =="
cat > build/MANIFEST.MF <<EOF
MIDlet-1: SocketProbe, , Probe
MIDlet-Name: SocketProbe
MIDlet-Vendor: winsucker
MIDlet-Version: 1.0.0
MicroEdition-Configuration: CLDC-1.1
MicroEdition-Profile: MIDP-2.0
EOF
(cd build/pre && "$JDK/jar" cfm "$PWD/../../dist/SocketProbe.jar" \
    "$PWD/../MANIFEST.MF" .)

SIZE=$(stat -c %s dist/SocketProbe.jar)
cat > dist/SocketProbe.jad <<EOF
MIDlet-1: SocketProbe, , Probe
MIDlet-Name: SocketProbe
MIDlet-Vendor: winsucker
MIDlet-Version: 1.0.0
MIDlet-Jar-URL: SocketProbe.jar
MIDlet-Jar-Size: $SIZE
MicroEdition-Configuration: CLDC-1.1
MicroEdition-Profile: MIDP-2.0
EOF
echo "OK: dist/SocketProbe.jar ($SIZE bytes) + dist/SocketProbe.jad"
