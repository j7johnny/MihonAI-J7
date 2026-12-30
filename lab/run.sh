#!/usr/bin/env bash
set -euo pipefail
adb root; sleep 3; adb wait-for-device
adb shell mkdir -p /data/local/tmp/ocr
adb push models /data/local/tmp/ocr/ > /dev/null
adb push pages /data/local/tmp/ocr/ > /dev/null
adb shell chmod -R 777 /data/local/tmp/ocr
adb install -r -t "$(find translation/build/outputs/apk/androidTest -name '*.apk')"
adb logcat -G 16M
adb shell am instrument -w -e class mihonai.translation.OcrCompare \
  mihonai.translation.test/androidx.test.runner.AndroidJUnitRunner | tee instrument.txt
adb logcat -d > logcat.txt || true
adb pull /data/data/mihonai.translation.test/files/ocr results || true
grep -q '^OK' instrument.txt || { grep -E 'AndroidRuntime|TestRunner|OcrCompare|FATAL' logcat.txt | tail -60; exit 1; }
