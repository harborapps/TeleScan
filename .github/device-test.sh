#!/bin/bash
# Installs the app on the emulator, runs the walkthrough, and collects screenshots.
mkdir -p rep; P=com.harborapps.telescan
adb install -r app/build/outputs/apk/debug/app-debug.apk; adb install -r app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
adb logcat -c; adb shell am instrument -w -r $P.test/androidx.test.runner.AndroidJUnitRunner > rep/test.txt 2>&1
adb logcat -d -s TeleScan AndroidRuntime DEBUG libc > rep/logcat.txt
adb pull /sdcard/Android/data/$P/files/shots rep/ || true
tail -40 rep/test.txt; grep -q "^OK (" rep/test.txt
