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
run_tests() {
  adb shell am instrument -w -r -e expectedPageSize "$size" "$@" "$app.test/androidx.test.runner.AndroidJUnitRunner" | tee results.txt
  grep -Eq 'OK \([1-9][0-9]* tests?\)' results.txt
}
run_tests -e class com.smsclassifier.app.classification.NativePageSizeTest
run_tests -e notClass com.smsclassifier.app.classification.NativePageSizeTest
