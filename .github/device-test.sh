#!/bin/bash
# Installs the app on the emulator, runs the walkthrough, and collects screenshots.
mkdir -p rep; P=com.harborapps.telescan
adb install -r app/build/outputs/apk/debug/app-debug.apk; adb install -r app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
adb shell settings put global hide_error_dialogs 1; adb shell am force-stop com.google.android.apps.nexuslauncher
adb shell mkdir -p /data/local/tmp/shots; adb logcat -c; adb push sample.tsn /data/local/tmp/sample.tsn; adb shell chmod 644 /data/local/tmp/sample.tsn
(adb logcat -s TeleScan AndroidRuntime DEBUG > rep/logcat.txt) & L=$!
( while sleep 15; do timeout 20 adb pull /data/local/tmp/shots rep/ >/dev/null 2>&1; done ) & W=$!
run() { timeout $2 adb shell am instrument -w -r -e class $P.WalkthroughTest#$1 $P.test/androidx.test.runner.AndroidJUnitRunner > rep/$1.txt 2>&1; }
run screens 400; run camera 200; run sampleScan 1000; kill $L $W; cat rep/screens.txt rep/camera.txt rep/sampleScan.txt > rep/test.txt
timeout 60 adb pull /data/local/tmp/shots rep/
for f in rep/shots/*.png; do convert "$f" -resize 540x "$f" 2>/dev/null; done
tail -40 rep/test.txt; test $(grep -c "^OK (" rep/test.txt) = 3
