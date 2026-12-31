#!/usr/bin/env bash
# Fails unless the given APK is a Stable Lumora: the Stable app id, and nothing of MemoryBook or the AI agents in
# its code, resources, manifest or permissions. Usage: scripts/check-stable-build.sh app.apk
set -euo pipefail
APK="${1:?APK path}"
AAPT2="$(ls -d "${ANDROID_HOME:?}"/build-tools/*/aapt2 | sort -V | tail -1)"
WORK="$(mktemp -d)"
trap 'rm -rf "$WORK"' EXIT

unzip -q "$APK" -d "$WORK/apk"
"$AAPT2" dump badging "$APK" > "$WORK/badging.txt"
"$AAPT2" dump xmltree --file AndroidManifest.xml "$APK" > "$WORK/manifest.txt"
"$AAPT2" dump permissions "$APK" > "$WORK/permissions.txt"
"$AAPT2" dump resources "$APK" > "$WORK/resources.txt"

fail=0
grep -Eq "^package: name='com\.aman\.lumora\.stable(\.debug)?'" "$WORK/badging.txt" \
  || { echo "::error::Not the Stable app id: $(head -1 "$WORK/badging.txt")"; fail=1; }

# Code, resources and manifest. -a reads the binary files as text.
for word in memorybook firebase agenttools 'lumora/agent' 'lumora/backup' 'com/google/mlkit' 'com\.google\.mlkit'; do
  if grep -raiq -e "$word" "$WORK/apk" "$WORK/manifest.txt" "$WORK/resources.txt"; then
    echo "::error::Stable APK mentions '$word':"
    grep -raioh -e ".\{0,60\}$word.\{0,60\}" "$WORK/apk" "$WORK/manifest.txt" "$WORK/resources.txt" | head -5
    fail=1
  fi
done

for permission in INTERNET RECORD_AUDIO SET_WALLPAPER POST_NOTIFICATIONS; do
  if grep -q "android\.permission\.$permission'" "$WORK/permissions.txt"; then
    echo "::error::Stable APK asks for $permission"
    fail=1
  fi
done

[ "$fail" = 0 ] && echo "Stable build check passed: $APK"
exit "$fail"
