#!/bin/bash
set -euo pipefail
mkdir -p evidence
capture() {
    if [[ -n "${trace_pid:-}" ]]; then
        kill "$trace_pid" 2>/dev/null || true
        wait "$trace_pid" || true
    fi
    adb logcat -b crash -d > evidence/crashes.txt || true
    adb shell dumpsys activity exit-info io.github.cordihost > evidence/exits.txt || true
    if [[ -n "${log_pid:-}" ]]; then kill "$log_pid" 2>/dev/null || true; fi
    adb exec-out screencap -p > evidence/last-screen.png || true
    for file in home terminal power desktop-graphics desktop-compatibility desktop-restored linux linux-decoded android-desktop exchange agent consent preview folder browser resources traffic incoming \
        browser-debug picker-debug incoming-debug software-terminal software-desktop software-debug software-home software-device \
        software-tabs software-progress \
        desktop-picker desktop-settings desktop-performance desktop-portrait desktop-fullscreen desktop-keyboard desktop-windows desktop-files \
        desktop-editor desktop-software desktop-clipboard desktop-images desktop-file-copy desktop-maximized desktop-scroll \
        desktop-installed desktop-geany desktop-debug desktop-resize-debug; do
        if adb shell run-as io.github.cordihost test -s "files/$file.png"; then
            adb exec-out run-as io.github.cordihost cat "files/$file.png" > "evidence/$file.png"
        fi
    done
    for file in tiles gles resize power presentation scroll software-power; do
        if adb shell run-as io.github.cordihost test -s "files/$file.json"; then
            adb exec-out run-as io.github.cordihost cat "files/$file.json" > "evidence/$file.json"
        fi
    done
    if [[ -n "${guest_pid:-}" ]]; then kill "$guest_pid" 2>/dev/null || true; fi
}
trap capture EXIT
# A cold API 35 image can get stuck in a Pixel Launcher ANR before we
# install anything. Only restart a disposable hosted runner's empty AVD.
# Keep the original failure as evidence. Do not retry an installed APK.
restart_empty_emulator() {
    local packages
    [[ "${GITHUB_ACTIONS:-}" == true && "${RUNNER_ENVIRONMENT:-}" == github-hosted ]] || return 1
    [[ "$(adb get-serialno)" == emulator-* && "$(adb shell getprop ro.kernel.qemu)" == 1 ]] || return 1
    packages=$(adb shell pm list packages io.github.cordihost)
    [[ -z "$packages" ]] || return 1
    adb exec-out screencap -p > evidence/before-install-launcher.png
    echo "Pixel Launcher unresponsive before installation, restarting the empty emulator once" | tee -a evidence/launcher.txt
    adb reboot
    timeout 45 adb wait-for-disconnect
    timeout 120 adb wait-for-device
    local start=$SECONDS
    until [[ "$(adb shell getprop sys.boot_completed 2>/dev/null)" == 1 ]]; do
        (( SECONDS - start < 180 )) || return 1
        sleep 2
    done
    adb shell cmd package wait-for-background-handler --timeout 45000
}

# On API 35, boot completion and empty PackageManager handlers can both
# precede HOME finishing its broadcast backlog. Require four quiet samples
# and the launcher's focused window. Never dismiss an ANR or retry a test.
wait_for_launcher() {
    local stage="$1" start=$SECONDS previous=0 idle_before=0 quiet=0 report=30
    local cpu user nice kernel idle io irq softirq steal rest total delta focus home=unknown launcher
    while (( SECONDS - start < 300 )); do
        read -r cpu user nice kernel idle io irq softirq steal rest < <(adb shell head -n 1 /proc/stat)
        [[ "$cpu" == cpu ]]
        total=$(( user + nice + kernel + idle + io + irq + softirq + steal ))
        delta=$(( total - previous ))
        if (( previous > 0 && delta > 0 && (idle - idle_before) * 100 >= delta * 60 )); then
            quiet=$(( quiet + 1 ))
        else
            quiet=0
        fi
        if (( quiet >= 4 )); then
            # sys.boot_completed may still resolve HOME to Settings' temporary
            # FallbackHome. Recheck the component until the real launcher owns focus.
            home=$(adb shell cmd package resolve-activity --brief -a android.intent.action.MAIN \
                -c android.intent.category.HOME | tr -d '\r' | tail -n 1)
            launcher=${home%%/*}
            focus=$(adb shell dumpsys window displays | grep 'mCurrentFocus=' || true)
            if [[ "$stage" == before-install && "$launcher" == com.google.android.apps.nexuslauncher &&
                  "$focus" == *"Application Not Responding: $launcher}"* ]] && (( quiet >= 10 )); then
                echo "$stage $focus" | tee -a evidence/launcher.txt
                restart_empty_emulator
                wait_for_launcher after-reboot
                return
            fi
            if [[ "$home" == ?*/?* && "$home" != *FallbackHome && "$launcher" != android &&
                  "$focus" == *" $launcher/"* ]]; then
                echo "$stage launcher ready after $((SECONDS - start)) s ($home)" | tee -a evidence/launcher.txt
                return 0
            fi
        fi
        if (( SECONDS - start >= report && delta > 0 )); then
            echo "$stage waiting at $((SECONDS - start)) s (idle=$(((idle - idle_before) * 100 / delta))% quiet=$quiet home=$home)" \
                | tee -a evidence/launcher.txt
            report=$((report + 30))
        fi
        previous=$total
        idle_before=$idle
        sleep 2
    done
    echo "$stage launcher did not settle (quiet=$quiet home=$home)" | tee -a evidence/launcher.txt
    adb shell dumpsys window displays | grep 'mCurrentFocus=' >> evidence/launcher.txt || true
    return 1
}
# Boot already starts HOME. A second launch while system apps are still
# handling the boot broadcasts can block the launcher on a cold AVD.
adb shell cmd package wait-for-background-handler --timeout 45000
wait_for_launcher before-install
adb install -r dist/apks/CordiHost.apk
adb install -r dist/apks/instrumentation.apk
adb shell cmd package wait-for-handler --timeout 45000
adb shell cmd package wait-for-background-handler --timeout 45000
wait_for_launcher after-install
test_class=io.github.cordihost.SoftwareSessionTest
runner=io.github.cordihost.test/io.github.cordihost.HostTestRunner
if [[ "${1:-console}" = software ]]; then
    adb logcat -T 1 -s CordiCheck:I CordiDisplay:W AndroidRuntime:E lmkd:I libc:E > evidence/progress.txt &
    log_pid=$!
    soak=false
    if [[ "${2:-short}" = soak ]]; then soak=true; fi
    adb shell am instrument -w -r -e class "$test_class" -e cordiScreenTest true -e cordiSoak "$soak" "$runner" | tee evidence/device.txt
    grep -Eq 'OK \(1 test\)' evidence/device.txt
    adb shell run-as io.github.cordihost test -s files/software-power.json
    exit
fi
# Exercise actual notification actions in the console suite. The software
# suite runs with Android 13+ notification permission left ungranted.
adb shell pm grant io.github.cordihost android.permission.POST_NOTIFICATIONS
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
# Limit tracing to the X11 comparison in the disposable console emulator.
# Use a pinned host tool with the system perfetto service, without adb root.
recorder="$RUNNER_TEMP/record_android_trace"
curl -fsSL --retry 3 https://raw.githubusercontent.com/google/perfetto/v59.1/tools/record_android_trace -o "$recorder"
echo "3ddaeac2c8071e079f7f76e002a880e0fc44a13a4d710817081e7223c9693388  $recorder" | sha256sum -c -
adb logcat -T 1 -s CordiCheck:I CordiDisplay:W ActivityTaskManager:I AndroidRuntime:E chromium:W lmkd:I > evidence/progress.txt &
log_pid=$!
(
    until grep -q 'CordiCheck: BeginPresentationTrace' evidence/progress.txt; do sleep .25; done
    exec python3 -u "$recorder" -c scripts/presentation.pftxt -n -o evidence/presentation.perfetto-trace
) > evidence/perfetto.log 2>&1 &
trace_pid=$!
adb shell am instrument -w -r -e notClass "$test_class" -e projectFixture "$fixture" \
    -e cordiScreenTest true -e cordiTrace true "$runner" | tee evidence/device.txt
grep -Eq 'OK \([1-9][0-9]* tests?\)' evidence/device.txt
for file in power gles resize presentation scroll; do
    adb shell run-as io.github.cordihost test -s "files/$file.json"
done
timeout 120 tail --pid="$trace_pid" -f /dev/null
wait "$trace_pid"
trace_pid=''
test -s evidence/presentation.perfetto-trace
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
