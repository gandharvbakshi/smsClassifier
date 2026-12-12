#!/usr/bin/env bash
# Only run on an empty disposable emulator. Never request a role or touch the system inbox.
set -euo pipefail
test "$(adb shell getprop ro.kernel.qemu | tr -d '\r')" = 1
app=com.smsclassifier.app.activationqa
mkdir -p synthetic-screens
adb install -r app/build/outputs/apk/debug/app-debug.apk
adb install -r app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
adb shell pm grant "$app" android.permission.POST_NOTIFICATIONS
adb shell am instrument -w -r "$app.test/androidx.test.runner.AndroidJUnitRunner" | tee synthetic-screens/results.txt
for name in 01-inbox 02-transactions 03-warning 04-upcoming 05-protection 06-history; do
  adb exec-out run-as "$app" cat "files/$name.png" > "synthetic-screens/$name.png" || true
done
grep -Eq 'OK \([0-9]+ tests?\)' synthetic-screens/results.txt
for file in synthetic-screens/*.png; do
  test "$(head -c 8 "$file" | od -An -tx1 | tr -d ' ')" = 89504e470d0a1a0a
done
