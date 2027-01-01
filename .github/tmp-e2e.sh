set -e
# Anything left running in the background would keep the step open.
trap 'kill $(jobs -p) 2>/dev/null; pkill -f lumora-server; adb emu kill >/dev/null 2>&1 || true' EXIT
adb logcat -c
# Live, so the job log shows where a stuck run is.
adb logcat -v time E2E:I TestRunner:I AndroidRuntime:E ActivityManager:W Lumora:V '*:S' > /tmp/live.txt &
tail -F /tmp/live.txt &
( cd server && go build -o /tmp/lumora-server . )
/tmp/lumora-server -config /tmp/cfg > /tmp/server.out 2>&1 &
sleep 2
A=http://127.0.0.1:8766
TOKEN=$(curl -s $A/ | grep -o 'name="token" value="[^"]*"' | head -1 | cut -d'"' -f4)
curl -s -o /dev/null --data-urlencode token=$TOKEN --data-urlencode "name=CI PC" --data-urlencode dir=/tmp/backup $A/add
LOC=$(curl -s $A/ | grep -o 'name="id" value="[^"]*"' | head -1 | cut -d'"' -f4)
CODE=$(curl -s -d "token=$TOKEN&id=$LOC" $A/pair | grep -o 'lumorabackup1:[A-Za-z0-9_-]*' | head -1)
# Stands in for the owner tapping Approve on the PC.
( while true; do
    DEV=$(curl -s $A/ | grep -o 'name="device" value="[^"]*"><input type="hidden" name="yes"' | head -1 | cut -d'"' -f4)
    [ -n "$DEV" ] && curl -s -o /dev/null -d "token=$TOKEN&device=$DEV&yes=1" $A/decide && echo approved >> /tmp/approvals
    sleep 2
  done ) &
adb install -r -g app/build/outputs/apk/insider/debug/app-insider-debug.apk
adb install -r -g app/build/outputs/apk/androidTest/insider/debug/app-insider-debug-androidTest.apk
timeout 600 adb shell am instrument -w -e class com.aman.lumora.backup.ReminderRunTest com.aman.lumora.debug.test/androidx.test.runner.AndroidJUnitRunner | tee /tmp/instrument.txt || true
mkdir -p out
cat /tmp/instrument.txt
if ! grep -q '^OK (1 test)' /tmp/instrument.txt; then
  adb shell dumpsys activity top | grep -E "ACTIVITY|mResumed" | head -20 || true
  PID=$(adb shell pidof com.aman.lumora.debug | tr -d '\r')
  [ -n "$PID" ] && adb shell run-as com.aman.lumora.debug kill -3 $PID && sleep 5 && adb logcat -d --pid=$PID | grep -A40 '"Instr:\|"main"\|DefaultDispatcher' | head -250
fi
cp /tmp/live.txt out/logcat.txt || true
adb pull /sdcard/Android/data/com.aman.lumora.debug/files/. out/ || true
cp /tmp/instrument.txt /tmp/server.out /tmp/approvals out/ || true
( cd /tmp/backup && find . -type f | sort ) > out/server-files.txt || true
cat out/server-files.txt
grep -q '^OK (1 test)' /tmp/instrument.txt
