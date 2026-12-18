#!/usr/bin/env bash
# Use an empty emulator and the isolated build without SMS, contacts or internet access.
set -euo pipefail
test "$(adb shell getprop ro.kernel.qemu | tr -d '\r')" = 1
size="$(adb shell getconf PAGE_SIZE | tr -d '\r')"
echo "Android memory page size $size"
adb shell cat /proc/meminfo | grep -E "^(MemTotal|MemAvailable):"
test "$size" = "${1:?expected page size}"
app=com.smsclassifier.app.activationqa
# Require an unlocked, fully booted emulator before installing either APK.
timeout 90 bash -c 'until [[ "$(adb shell getprop sys.boot_completed | tr -d "\r")" = 1 ]] && adb shell dumpsys user | grep -q RUNNING_UNLOCKED; do sleep 1; done'
adb install -r app/build/outputs/apk/debug/app-debug.apk
adb install -r app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
adb shell pm grant "$app" android.permission.POST_NOTIFICATIONS
# All images are Android 14 or newer. Wait for installation broadcasts already
# queued, without requiring background services to stop publishing new ones.
timeout 90 adb shell am wait-for-broadcast-barrier

diagnostics() {
  # Only ever run on a fresh emulator with synthetic fixtures.
  adb logcat -d -s NotifRouteTest:I || true
  adb shell dumpsys activity exit-info "$app" || true
  adb logcat -b crash -d | head -100 || true
  adb logcat -b system -b main -b events -d | grep -Ei "kill.*smsclassifier|am_crash|am_anr|am_proc_died.*smsclassifier|lowmemorykiller|fatal signal|instrumentation failed|AndroidRuntime.*Exception" | tail -40 || true
}
run_tests() {
  local label="$1" minimum="$2" results="results-$1.txt"
  shift 2
  if ! timeout 480 adb shell am instrument -w -r -e expectedPageSize "$size" "$@" "$app.test/androidx.test.runner.AndroidJUnitRunner" | tr -d '\r' | tee "$results"; then
    diagnostics
    return 1
  fi
  # Check the runner's declared inventory and every status, including skipped tests.
  local count
  count="$(awk '/^INSTRUMENTATION_STATUS: numtests=[0-9]+$/ {split($0,a,"="); print a[2]; exit}' "$results")"
  if [[ ! "$count" =~ ^[0-9]+$ ]] || (( count < minimum )) ||
      [[ "$(grep -c '^INSTRUMENTATION_STATUS_CODE: 0$' "$results")" != "$count" ]] ||
      grep -Eq '^INSTRUMENTATION_STATUS_CODE: -' "$results" ||
      ! grep -Fxq "OK ($count tests)" "$results" ||
      ! grep -Fxq 'INSTRUMENTATION_CODE: -1' "$results"; then
    echo "Incomplete or failing $label suite"
    diagnostics
    return 1
  fi
}

classifier=com.smsclassifier.app.classification.NativePageSizeTest
run_tests classifier 2 -e class "$classifier"
run_tests remaining 23 -e notClass "$classifier"
# Exercise recreation and final destruction in fresh instrumentation processes.
if [[ "$(adb shell getprop ro.build.version.sdk | tr -d '\r')" == 35 ]]; then
  for pass in {1..6}; do
    run_tests "routing-$pass" 3 -e class com.smsclassifier.app.ui.NotificationContentRoutingTest
  done
fi
