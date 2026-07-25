#!/bin/sh
# Builds the throwaway TLS-probe MIDlet (native-TLS plan, Task 12).
#
# Same pipeline as the app's build.sh - JDK 8 javac at -source/-target 1.3,
# then ProGuard -microedition for the CLDC split-verifier StackMaps - because
# the E71 rejects anything else. Separate from build.sh so the probe can never
# end up in a shipped jar.
#
# Unlike tools/socket-probe (one self-contained class), this one links the real
# app code: the whole nok.core tree plus nok/sys/TlsSocket.java, which is the
# point - the probe proves THAT code handshakes on a MIDP stack, so compiling a
# transliteration of it would prove nothing. res/tls is copied in as well: the
# pinned root is loaded from the jar at "/tls/usertrust-rsa-root.der" and a jar
# without it cannot validate anything.
set -e
cd "$(dirname "$0")"
ROOT="$(cd ../.. && pwd)"
JDK="$ROOT/tools/jdk8/bin"
LIB="$ROOT/tools/lib"
BOOT="$LIB/cldcapi11-2.0.4.jar:$LIB/midpapi20-2.0.4.jar:$LIB/microemu-jsr-75-2.0.4.jar"
# No JSR-75 jar here: nok.core imports no javax at all, and TlsSocket needs
# only javax.microedition.io (SocketConnection), which midpapi20 supplies.

rm -rf build dist
mkdir -p build/classes build/pre dist

echo "== compiling =="
find "$ROOT/src/nok" -name '*.java' > build/sources.txt
echo "$ROOT/src/nok/sys/TlsSocket.java" >> build/sources.txt
echo "HttpProbe.java" >> build/sources.txt
# The core tree is compiled wholesale rather than hand-picking the tls classes:
# the list would go stale, and ProGuard's shrinker drops whatever the probe
# does not reach anyway.
"$JDK/javac" -source 1.3 -target 1.3 -Xlint:-options -bootclasspath "$BOOT" \
    -d build/classes @build/sources.txt

echo "== preverifying =="
"$JDK/java" -jar "$ROOT/tools/proguard/lib/proguard.jar" \
    -microedition -dontoptimize -dontobfuscate -dontnote -dontwarn \
    -libraryjars "$BOOT" \
    -injars build/classes \
    -outjars build/pre \
    -keep 'public class HttpProbe { *; }' >/dev/null
# -keep on HttpProbe is the sole shrinking root, exactly as the app build keeps
# only the MIDlet: TlsSocket and the nok.core.tls stack survive because the
# probe reaches them, and the rest of nok.core (Emoji, the vault crypto, the
# index) is dropped.

echo "== packaging =="
cp -r "$ROOT/res/tls" build/pre/tls
# Injected after preverification, same as the app build does for icon/emoji/tls:
# it is a resource, not code, and must not pass through ProGuard as an input.
cat > build/MANIFEST.MF <<EOF
MIDlet-1: HttpProbe, , HttpProbe
MIDlet-Name: HttpProbe
MIDlet-Vendor: winsucker
MIDlet-Version: 1.0.0
MicroEdition-Configuration: CLDC-1.1
MicroEdition-Profile: MIDP-2.0
EOF
(cd build/pre && "$JDK/jar" cfm "$PWD/../../dist/HttpProbe.jar" \
    "$PWD/../MANIFEST.MF" .)

SIZE=$(stat -c %s dist/HttpProbe.jar)
cat > dist/HttpProbe.jad <<EOF
MIDlet-1: HttpProbe, , HttpProbe
MIDlet-Name: HttpProbe
MIDlet-Vendor: winsucker
MIDlet-Version: 1.0.0
MIDlet-Jar-URL: HttpProbe.jar
MIDlet-Jar-Size: $SIZE
MicroEdition-Configuration: CLDC-1.1
MicroEdition-Profile: MIDP-2.0
EOF
# MIDlet-Jar-Size must be the exact byte count of the jar next to it, so the
# jad can only be written after packaging.
echo "OK: dist/HttpProbe.jar ($SIZE bytes) + dist/HttpProbe.jad"
