#!/bin/sh
# Runs the scanner's rotation contract on a booted emulator with an emulated
# back camera: installs the instrumentation APK with its runtime permissions
# (the camera) and runs ScannerImageInstrumentation with rotationOnly, which
# needs no ML Kit model. `am instrument` exits 0 on a failed contract, so the
# result line decides.
set -eu
apk=$(ls android/build/outputs/apk/androidTest/debug/*.apk)
adb install -r -t -g "$apk"
output=$(adb shell am instrument -w -e rotationOnly true dev.pam.scanner.test/dev.pam.scanner.ScannerImageInstrumentation)
printf '%s\n' "$output"
case "$output" in
    *"PASS scanner rotation"*) ;;
    *) exit 1 ;;
esac
