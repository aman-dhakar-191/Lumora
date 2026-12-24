set -x
P=com.aman.lumora.debug
mkdir -p shots seed
adb install -g app/build/outputs/apk/insider/debug/app-insider-debug.apk
NOW=$(($(date +%s) * 1000))
cat > seed/lumora_settings.xml <<X
<?xml version='1.0' encoding='utf-8' standalone='yes' ?>
<map><boolean name="secure_screenshots" value="false" /></map>
X
cat > seed/lumora_agents.xml <<X
<?xml version='1.0' encoding='utf-8' standalone='yes' ?>
<map><boolean name="enabled" value="true" /><boolean name="places" value="true" /></map>
X
cat > seed/agent_tools_access.xml <<X
<?xml version='1.0' encoding='utf-8' standalone='yes' ?>
<map>
<string name="a">{&quot;package&quot;:&quot;com.android.chrome&quot;,&quot;label&quot;:&quot;Chrome&quot;,&quot;allowed&quot;:true,&quot;at&quot;:$NOW}</string>
<string name="b">{&quot;package&quot;:&quot;com.example.bridge&quot;,&quot;label&quot;:&quot;Agent Bridge&quot;,&quot;allowed&quot;:false,&quot;at&quot;:$NOW}</string>
</map>
X
cat > seed/agent_tools_activity.json <<X
[{"time":$((NOW-7200000)),"agentPackage":"com.example.bridge","agentLabel":"Agent Bridge","tool":"set_wallpaper","reason":"","arguments":"{\"id\":\"ms:image:12\"}","outcome":"error","message":"Changing the wallpaper is off in Lumora's settings.","durationMs":12},
{"time":$((NOW-60000)),"agentPackage":"com.example.bridge","agentLabel":"Agent Bridge","tool":"find_photos","reason":"the user asked for yesterday's photos","arguments":"{\"from\":\"2026-12-23\",\"to\":\"2026-12-23\",\"limit\":20}","outcome":"done","message":"","durationMs":143}]
X
adb shell am start -n $P/com.aman.lumora.MainActivity; sleep 8; adb shell am force-stop $P
adb shell run-as $P mkdir -p shared_prefs files
for f in seed/*; do
  n=$(basename $f); adb push $f /data/local/tmp/$n
  case $n in *.xml) d=shared_prefs;; *) d=files;; esac
  adb shell run-as $P cp /data/local/tmp/$n $d/$n
done
adb root; sleep 3
shot() { sleep 3; adb exec-out screencap -p > shots/$1.png; }
tap() { adb shell uiautomator dump /sdcard/u.xml >/dev/null; adb exec-out cat /sdcard/u.xml > seed/u.xml
  python3 - "$1" <<'P' > seed/xy
import re,sys
s=open('seed/u.xml').read()
m=re.search(r'(?:text|content-desc)="%s"[^>]*?bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"'%re.escape(sys.argv[1]),s)
if m:
    a,b,c,d=map(int,m.groups()); print((a+c)//2,(b+d)//2)
P
  [ -s seed/xy ] && adb shell input tap $(cat seed/xy); }
for mode in no yes; do
  adb shell cmd uimode night $mode; adb shell am force-stop $P
  adb shell am start -n $P/com.aman.lumora.agent.AgentAccessScreenActivity; sleep 5; shot access-$mode
  tap Clear; shot clear-$mode; tap Cancel; sleep 1
  adb shell am force-stop $P; adb shell am start -n $P/com.aman.lumora.MainActivity; sleep 6
  tap Settings; sleep 2
  for i in 1 2 3 4 5 6; do adb shell input swipe 500 1800 500 900 400; sleep 1; adb shell uiautomator dump /sdcard/u.xml >/dev/null; adb shell cat /sdcard/u.xml | grep -q "Agent apps and activity" && break; done
  shot settings-$mode
done
adb shell am force-stop $P
adb shell run-as $P rm files/agent_tools_activity.json shared_prefs/agent_tools_access.xml
adb shell am start -n $P/com.aman.lumora.agent.AgentAccessScreenActivity; sleep 5; shot empty
