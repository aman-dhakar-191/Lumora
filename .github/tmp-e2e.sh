set -ex
adb logcat -c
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
adb shell am instrument -w -e code "$CODE" com.aman.lumora.debug.test/androidx.test.runner.AndroidJUnitRunner | tee /tmp/instrument.txt
mkdir -p out
adb logcat -d -s E2E:I AndroidRuntime:E TestRunner:I > out/logcat.txt || true
adb pull /sdcard/Android/data/com.aman.lumora.debug/files/. out/ || true
cp /tmp/instrument.txt /tmp/server.out /tmp/approvals out/ || true
( cd /tmp/backup && find . -type f | sort ) > out/server-files.txt || true
cat out/logcat.txt out/server-files.txt
grep -q '^OK (1 test)' /tmp/instrument.txt
