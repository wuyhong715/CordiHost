#!/bin/bash
set -euo pipefail
mkdir -p evidence
capture() {
    adb logcat -b crash -d > evidence/crashes.txt || true
    adb shell dumpsys activity exit-info io.github.cordihost > evidence/exits.txt || true
    if [[ -n "${log_pid:-}" ]]; then kill "$log_pid" 2>/dev/null || true; fi
    adb exec-out screencap -p > evidence/last-screen.png || true
    for file in home terminal linux linux-decoded android-desktop exchange agent consent preview folder browser resources traffic incoming \
        browser-debug picker-debug incoming-debug software-terminal software-desktop software-debug software-home software-device \
        software-tabs software-progress \
        desktop-picker desktop-settings desktop-performance desktop-portrait desktop-fullscreen desktop-keyboard desktop-windows desktop-files \
        desktop-editor desktop-software desktop-clipboard desktop-images desktop-file-copy desktop-maximized \
        desktop-installed desktop-geany desktop-debug; do
        if adb shell run-as io.github.cordihost test -s "files/$file.png"; then
            adb exec-out run-as io.github.cordihost cat "files/$file.png" > "evidence/$file.png"
        fi
    done
    if adb shell run-as io.github.cordihost test -s files/tiles.json; then
        adb exec-out run-as io.github.cordihost cat files/tiles.json > evidence/tiles.json
    fi
    if [[ -n "${guest_pid:-}" ]]; then kill "$guest_pid" 2>/dev/null || true; fi
}
trap capture EXIT
# The API 35 runner can report boot complete while its launcher is still
# processing first-boot and package broadcasts. Don't start a heavy install
# and instrumentation on top of that backlog. Leave any ANR dialog visible
# so a hung launcher (or app) cannot silently pass the screenshot checks.
adb shell am start -W -a android.intent.action.MAIN -c android.intent.category.HOME > /dev/null
adb shell cmd package wait-for-background-handler --timeout 45000
adb install -r dist/apks/CordiHost.apk
adb install -r dist/apks/instrumentation.apk
adb shell cmd package wait-for-handler --timeout 45000
adb shell cmd package wait-for-background-handler --timeout 45000
test_class=io.github.cordihost.SoftwareSessionTest
runner=io.github.cordihost.test/io.github.cordihost.HostTestRunner
if [[ "${1:-console}" = software ]]; then
    adb logcat -T 1 -s CordiCheck:I AndroidRuntime:E lmkd:I libc:E > evidence/progress.txt &
    log_pid=$!
    adb shell am instrument -w -r -e class "$test_class" "$runner" | tee evidence/device.txt
    grep -Eq 'OK \(1 test\)' evidence/device.txt
    exit
fi
# Give the system picker a fresh fixture in this temporary emulator. Only
# the system confirmation dialog can grant CordiHost access to this tree.
fixture="Cordi-$(cut -c1-8 /proc/sys/kernel/random/uuid)"
adb shell mkdir "/sdcard/$fixture"
adb shell mkdir -p "/sdcard/$fixture/Project/src"
printf '来自手机的测试项目\n' > "$RUNNER_TEMP/readme.txt"
adb push "$RUNNER_TEMP/readme.txt" "/sdcard/$fixture/Project/说明.txt"
adb push guest/cli/cordi.c "/sdcard/$fixture/Project/src/cordi.c"
# 10.0.2.2 in the Android emulator reaches only the runner's loopback.
# Avoid multiplexing large binary transfers with adb's test control stream.
port=$(printf '%04X' 14765)
listening() { grep -q "0100007F:$port 00000000:0000 0A " /proc/net/tcp; }
if listening; then echo 'Test loopback port in use'; exit 1; fi
scripts/qemu-console.sh > evidence/qemu.log 2>&1 &
guest_pid=$!
for _ in $(seq 1 180); do
    listening && break
    kill -0 "$guest_pid" || { cat evidence/qemu.log; exit 1; }
    sleep 1
done
listening
adb logcat -T 1 -s CordiCheck:I ActivityTaskManager:I AndroidRuntime:E chromium:W lmkd:I > evidence/progress.txt &
log_pid=$!
adb shell am instrument -w -r -e notClass "$test_class" -e projectFixture "$fixture" "$runner" | tee evidence/device.txt
grep -Eq 'OK \([1-9][0-9]* tests?\)' evidence/device.txt
adb exec-out cat "/sdcard/$fixture/result/说明.txt" | cmp - "$RUNNER_TEMP/readme.txt"
adb exec-out cat "/sdcard/$fixture/result/src/cordi.c" | cmp - guest/cli/cordi.c
adb exec-out cat "/sdcard/$fixture/result/new.txt" | grep -qx 'from-debian'
adb shell test ! -e "/sdcard/$fixture/blocked.txt"
# Verify that stopping the Android session actually powered the kernel off
# and flushed the file to ext4, independently of terminal output.
timeout 60 tail --pid="$guest_pid" -f /dev/null
wait "$guest_pid"
guest_pid=''
image="$RUNNER_TEMP/cordi-guest/root.img"
debugfs -R 'cat /home/cordi/cordihost-test' "$image" 2>/dev/null | grep -qx persisted
e2fsck -fn "$image"
