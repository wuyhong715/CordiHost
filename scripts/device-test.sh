#!/bin/bash
set -euo pipefail
mkdir -p evidence
capture() {
    adb logcat -b crash -d > evidence/crashes.txt || true
    adb exec-out screencap -p > evidence/last-screen.png || true
    for file in home terminal linux linux-decoded android-desktop exchange agent consent preview; do
        if adb shell run-as io.github.cordihost test -s "files/$file.png"; then
            adb exec-out run-as io.github.cordihost cat "files/$file.png" > "evidence/$file.png"
        fi
    done
    adb reverse --remove tcp:14765 || true
    if [[ -n "${guest_pid:-}" ]]; then kill "$guest_pid" 2>/dev/null || true; fi
}
trap capture EXIT
adb install -r dist/apks/CordiHost.apk
adb install -r dist/apks/instrumentation.apk
scripts/qemu-console.sh > evidence/qemu.log 2>&1 &
guest_pid=$!
for _ in $(seq 1 180); do
    test ! -S "$RUNNER_TEMP/cordi-guest/console.sock" || break
    kill -0 "$guest_pid" || { cat evidence/qemu.log; exit 1; }
    sleep 1
done
test -S "$RUNNER_TEMP/cordi-guest/console.sock"
adb reverse tcp:14765 "localfilesystem:$RUNNER_TEMP/cordi-guest/console.sock"
adb shell am instrument -w -r io.github.cordihost.test/io.github.cordihost.HostTestRunner | tee evidence/device.txt
grep -Eq 'OK \([1-9][0-9]* tests?\)' evidence/device.txt
# Verify that stopping the Android session actually powered the kernel off
# and flushed the file to ext4, independently of terminal output.
timeout 60 tail --pid="$guest_pid" -f /dev/null
wait "$guest_pid"
guest_pid=''
image="$RUNNER_TEMP/cordi-guest/root.img"
debugfs -R 'cat /home/cordi/cordihost-test' "$image" 2>/dev/null | grep -qx persisted
e2fsck -fn "$image"
