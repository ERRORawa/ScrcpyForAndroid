#!/bin/sh
# Run from any directory with a JDK (11+) and the server's Android SDK platform.
# Compile both endpoints only into the disposable test classpath. No Gradle or device needed.
set -eu
cd "$(dirname "$0")/../../.."
sdk=${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}
if [ -z "$sdk" ] && [ -f local.properties ]; then
    sdk=$(sed -n 's/^sdk\.dir=//p' local.properties)
fi
android="$sdk/platforms/android-31/android.jar"
if [ ! -f "$android" ]; then
    echo 'Set ANDROID_HOME or sdk.dir to an SDK containing platform android-31.' >&2
    exit 1
fi
out=$(mktemp -d "${TMPDIR:-/tmp}/scrcpy-lan.XXXXXXXX")
trap 'rm -rf "$out"' EXIT
client=app/src/main/java/org/client/scrcpy
server=server/src/main/java/org/server/scrcpy
javac --release 8 -Xlint:-options -proc:none -cp "$android" -d "$out" \
    "$client/LanTransport.java" "$client"/model/*.java \
    "$server/LanServerTransport.java" "$server/LanSecureChannel.java" \
    "$server/DroidConnection.java" "$server/Ln.java" "$server/MediaPacketWriter.java" \
    "$server"/model/*.java server/src/lanTest/*.java
java -cp "$out" org.client.scrcpy.LanLoopbackTest
