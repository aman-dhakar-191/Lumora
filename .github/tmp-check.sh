P=com.aman.lumora.debug
A=$P/io.github.amandhakar.agenttools.AgentAccessActivity
mkdir -p seed
adb install -g app/build/outputs/apk/insider/debug/app-insider-debug.apk
NOW=$(($(date +%s) * 1000))
cat > seed/agent_tools_access.xml <<X
<?xml version='1.0' encoding='utf-8' standalone='yes' ?>
<map><string name="a">{&quot;package&quot;:&quot;com.android.chrome&quot;,&quot;label&quot;:&quot;Chrome&quot;,&quot;allowed&quot;:true,&quot;at&quot;:$NOW}</string></map>
X
# The old (0.14.3) log file, as it sits on a phone that is updating.
cat > seed/agent_tools_activity.json <<X
[{"time":$((NOW-60000)),"agentPackage":"com.example.bridge","agentLabel":"Agent Bridge","tool":"find_photos","reason":"old entry from before the update","arguments":"{\"limit\":20}","outcome":"done","message":"","durationMs":143}]
X
adb shell am start -n $P/com.aman.lumora.MainActivity >/dev/null; sleep 8; adb shell am force-stop $P
adb shell run-as $P mkdir -p shared_prefs files
for f in seed/*; do
  n=$(basename $f); adb push $f /data/local/tmp/$n >/dev/null
  case $n in *.xml) d=shared_prefs;; *) d=files;; esac
  adb shell run-as $P cp /data/local/tmp/$n $d/$n
done
adb root >/dev/null; sleep 3; adb shell settings put global hide_error_dialogs 1; adb shell am force-stop com.google.android.apps.nexuslauncher; sleep 5; adb logcat -c
dump() { sleep 3; adb shell uiautomator dump /sdcard/u.xml >/dev/null; adb exec-out cat /sdcard/u.xml > seed/u.xml
  echo "== $1: $(grep -o 'text="[^"]\+"' seed/u.xml | sed 's/text=//' | head -30 | tr '\n' ' ')"; }
tap() { python3 - "$1" <<'P' > seed/xy
import re,sys
s=open('seed/u.xml').read()
m=re.search(r'text="%s"[^>]*?bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"'%re.escape(sys.argv[1]),s)
if m:
    a,b,c,d=map(int,m.groups()); print((a+c)//2,(b+d)//2)
P
  if [ -s seed/xy ]; then adb shell input tap $(cat seed/xy); else echo "NOT FOUND: $1"; fi; }
for mode in no yes; do
  adb shell cmd uimode night $mode; adb shell am force-stop $P
  adb shell am start -n $A >/dev/null; sleep 4; dump "screen night=$mode"
done
echo "secure flag: $(adb shell dumpsys window windows | grep -A40 'AgentAccessActivity}' | grep -c SECURE)"
adb shell screencap -p /sdcard/s.png; echo "screenshot bytes (small means blank): $(adb shell stat -c %s /sdcard/s.png)"
tap Export; sleep 4; dump "after Export"; adb shell input keyevent 4; sleep 2
dump "back"; tap Clear; dump "after Clear"; tap "Clear activity"; dump "cleared"
echo "== crashes:"; adb logcat -d -s AndroidRuntime:E | head -40
echo "== activity files:"; adb shell run-as $P ls files no_backup no_backup/agent_tools_activity
