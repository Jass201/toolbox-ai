#!/usr/bin/env bash
# Runs inside the network-less builder container. Input: /in/project.zip  Output: /out/*.apk
set -euo pipefail
cd /work
unzip -q /in/project.zip -d project
cd project
# Use the image's pinned Gradle (no wrapper from the user project is executed).
export GRADLE_USER_HOME=/tmp/gradle-home
mkdir -p "$GRADLE_USER_HOME" && cp -r /opt/gradle-cache/. "$GRADLE_USER_HOME"/
echo "== Static analysis (lint) =="
gradle --offline --no-daemon -q lintDebug
echo "== Unit tests =="
gradle --offline --no-daemon -q testDebugUnitTest
echo "== Assemble =="
gradle --offline --no-daemon -q assembleDebug assembleRelease
cp app/build/outputs/apk/debug/app-debug.apk /out/debug.apk
cp app/build/outputs/apk/release/app-release-unsigned.apk /out/release-unsigned.apk
echo "== Verify =="
zipalign -c -p 4 /out/release-unsigned.apk
apksigner verify --verbose /out/debug.apk
echo "Build complete"
