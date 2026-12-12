#!/bin/bash
# AR Measure debug APK build script (runs in android-apk-builder container)
set -e
cd /project

export ANDROID_HOME=/opt/android-sdk
export JAVA_HOME=/usr/lib/jvm/java-17-openjdk-amd64
export PATH="$JAVA_HOME/bin:$ANDROID_HOME/cmdline-tools/latest/bin:$PATH"

# Accept licenses (already present in image, but be safe)
yes | sdkmanager --licenses > /dev/null 2>&1 || true

./gradlew --no-daemon assembleDebug "$@"

echo "=== Build finished ==="
ls -la app/build/outputs/apk/debug/ 2>/dev/null
