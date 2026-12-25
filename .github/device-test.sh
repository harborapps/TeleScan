#!/bin/bash
# Installs the app on the emulator, runs the walkthrough, and collects screenshots.
mkdir -p rep; P=com.harborapps.telescan
adb install -r app/build/outputs/apk/debug/app-debug.apk; adb install -r app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
adb shell settings put global hide_error_dialogs 1; adb shell am force-stop com.google.android.apps.nexuslauncher
adb shell mkdir -p /data/local/tmp/shots; adb logcat -c
timeout 1500 adb shell am instrument -w -r $P.test/androidx.test.runner.AndroidJUnitRunner > rep/test.txt 2>&1
timeout 30 adb logcat -d -s TeleScan AndroidRuntime DEBUG > rep/logcat.txt; timeout 60 adb pull /data/local/tmp/shots rep/
for f in rep/shots/*.png; do convert "$f" -resize 540x "$f" 2>/dev/null; done
tail -40 rep/test.txt; grep -q "^OK (" rep/test.txt
