set -uo pipefail
APK="$1"; P=com.aman.lumora.stable
BT="$(ls -d "$ANDROID_HOME"/build-tools/* | sort -V | tail -1)"
keytool -genkeypair -keystore /tmp/t.jks -storepass android -keypass android -alias t -keyalg RSA -dname CN=t -validity 3 >/dev/null 2>&1
"$BT/apksigner" sign --ks /tmp/t.jks --ks-pass pass:android --out /tmp/stable.apk "$APK"
echo 'KERNEL=="kvm", GROUP="kvm", MODE="0666", OPTIONS+="static_node=kvm"' | sudo tee /etc/udev/rules.d/99-kvm.rules >/dev/null
sudo udevadm control --reload-rules; sudo udevadm trigger --name-match=kvm
SM="$(find "$ANDROID_HOME/cmdline-tools" -name sdkmanager -type f | sort | tail -1)"
IMG="system-images;android-34;google_apis;x86_64"
yes | "$SM" "emulator" "$IMG" >/dev/null 2>&1
echo no | "$(dirname "$SM")/avdmanager" create avd -n s -k "$IMG" -d pixel_6 --force >/dev/null
export ANDROID_AVD_HOME="${ANDROID_AVD_HOME:-$HOME/.config/.android/avd}"
[ -d "$ANDROID_AVD_HOME/s.avd" ] || export ANDROID_AVD_HOME="$HOME/.android/avd"
"$ANDROID_HOME/emulator/emulator" -avd s -no-window -no-audio -no-boot-anim -gpu swiftshader_indirect >/tmp/emu.log 2>&1 &
ADB="$ANDROID_HOME/platform-tools/adb"
timeout 300 "$ADB" wait-for-device
for i in $(seq 1 120); do [ "$("$ADB" shell getprop sys.boot_completed 2>/dev/null | tr -d '\r')" = 1 ] && break; sleep 3; done
sleep 10
"$ADB" install /tmp/stable.apk
for perm in READ_MEDIA_IMAGES READ_MEDIA_VIDEO; do "$ADB" shell pm grant $P android.permission.$perm; done
"$ADB" shell 'mkdir -p /sdcard/DCIM/Camera; screencap -p /sdcard/DCIM/Camera/a.png; content call --uri content://media --method scan_volume --arg external_primary' >/dev/null
"$ADB" logcat -c
"$ADB" shell am start -W -n $P/com.aman.lumora.MainActivity
sleep 12
dump() { "$ADB" shell uiautomator dump /sdcard/u.xml >/dev/null; "$ADB" shell cat /sdcard/u.xml; }
texts() { echo "--- screen: $1"; dump | grep -oE '(text|content-desc)="[^"]+"' | sort -u | head -60; }
tap() { xy=$(dump | tr '>' '\n' | grep -E "(text|content-desc)=\"$1\"" | head -1 | grep -oE 'bounds="\[[0-9]+,[0-9]+\]\[[0-9]+,[0-9]+\]"' | grep -oE '[0-9]+' | tr '\n' ' '); read -r x1 y1 x2 y2 <<<"$xy"; [ -n "${x1:-}" ] && "$ADB" shell input tap $(((x1+x2)/2)) $(((y1+y2)/2)) && sleep 4 || echo "no '$1' to tap"; }
"$ADB" shell locksettings set-pin 1234
back() { "$ADB" shell input keyevent 4; sleep 3; }
"$ADB" shell wm size
texts start
tap Settings; texts settings
for i in 1 2 3 4; do "$ADB" shell input swipe 540 1900 540 500 300; sleep 2; texts "settings scrolled $i"; done
back
tap a.png; texts viewer
tap "Share photo"; texts share-menu; back; back
tap Albums; texts albums
"$ADB" shell input swipe 540 450 540 1900 1500; sleep 6; texts "pulled down on albums (private space)"
echo "--- crashes"
"$ADB" logcat -d | grep -E -A30 "FATAL EXCEPTION|ANR in $P" | head -60
"$ADB" shell pidof $P && echo "app still running"
"$ADB" emu kill >/dev/null 2>&1
