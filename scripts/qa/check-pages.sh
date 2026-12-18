#!/usr/bin/env bash
# Use an empty emulator and the isolated build without SMS, contacts or internet access.
set -euo pipefail
test "$(adb shell getprop ro.kernel.qemu | tr -d '\r')" = 1
size="$(adb shell getconf PAGE_SIZE | tr -d '\r')"
echo "Android memory page size $size"
test "$size" = "${1:?expected page size}"
app=com.smsclassifier.app.activationqa
adb install -r app/build/outputs/apk/debug/app-debug.apk
adb install -r app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
adb shell pm grant "$app" android.permission.POST_NOTIFICATIONS
# Finish boot and package replacement broadcasts before starting instrumentation.
adb shell am wait-for-broadcast-idle
run_tests() {
  adb shell am instrument -w -r -e expectedPageSize "$size" "$@" "$app.test/androidx.test.runner.AndroidJUnitRunner" | tee results.txt
  if ! grep -Eq 'OK \([1-9][0-9]* tests?\)' results.txt; then
    # Diagnostics are restricted to a fresh emulator with synthetic fixtures.
    adb shell dumpsys activity exit-info "$app" | head -60 || true
    adb logcat -b crash -d -t 100 || true
    adb logcat -b system -b main -b events -d | grep -Ei "kill.*smsclassifier|am_crash|am_anr|am_proc_died.*smsclassifier|lowmemorykiller|fatal signal|instrumentation failed|AndroidRuntime.*Exception" | tail -40 || true
    return 1
  fi
}
# Test the packaged classifier separately, then run every remaining test.
classifier=com.smsclassifier.app.classification.NativePageSizeTest
run_tests -e class "$classifier"
run_tests -e notClass "$classifier"
