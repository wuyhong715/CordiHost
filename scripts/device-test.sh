#!/bin/bash
set -euo pipefail
mkdir -p evidence
capture() {
    adb logcat -b crash -d > evidence/crashes.txt || true
    adb exec-out screencap -p > evidence/last-screen.png || true
    for file in home terminal; do
        if adb shell run-as io.github.cordihost test -s "files/$file.png"; then
            adb exec-out run-as io.github.cordihost cat "files/$file.png" > "evidence/$file.png"
        fi
    done
}
trap capture EXIT
adb install -r dist/apks/CordiHost.apk
adb install -r dist/apks/instrumentation.apk
adb shell am instrument -w -r io.github.cordihost.test/androidx.test.runner.AndroidJUnitRunner | tee evidence/device.txt
grep -Eq 'OK \([1-9][0-9]* tests?\)' evidence/device.txt
