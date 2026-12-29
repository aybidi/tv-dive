#!/bin/bash
# Walks the app through its main screens on an Android TV emulator.
# Saves screenshots and logs to smoke-out/ and fails if the app crashes or a basic check fails.
#
# usage: ci/smoke.sh path/to/app-debug.apk
# Optional: ANTHROPIC_API_KEY and SONIOX_API_KEY in the environment turn on the checks with real keys.

set -u
APK="$1"
PKG=dev.tvdive
OUT=smoke-out
BASE=http://127.0.0.1:8765
failures=0
mkdir -p "$OUT"

note() { echo; echo "### $*"; }
shot() { adb exec-out screencap -p > "$OUT/$1.png" 2>/dev/null || echo "screenshot $1 failed"; }
bad() { echo "CHECK FAILED: $*"; failures=$((failures + 1)); }
expect() { # expect "<description>" "<needle>" "<haystack>"
  if echo "$3" | grep -q -- "$2"; then echo "ok: $1"; else bad "$1 (wanted \"$2\", got \"$3\")"; fi
}
front() { adb shell dumpsys activity activities | grep -E 'topResumedActivity|mResumedActivity' | head -2 | tr -d '\r'; }
status() { curl -s --max-time 10 "$BASE/status?t=$TOKEN"; }
state() { status | sed -n 's/.*"state":"\([^"]*\)".*/\1/p'; }
open_app() { adb shell am start -W -n "$PKG/.MainActivity" > /dev/null 2>&1; sleep "${1:-3}"; }
act() { curl -s --max-time 60 --data-urlencode "name=$1" --data-urlencode "input=$2" "$BASE/act?t=$TOKEN"; }
say() { curl -s --max-time 20 -o /dev/null --data-urlencode "text=$1" "$BASE/say?t=$TOKEN"; }
flag() { status | sed -n "s/.*\"$1\":\([a-z]*\).*/\1/p"; }          # a true/false field of /status
field() { status | sed -n "s/.*\"$1\":\"\([^\"]*\)\".*/\1/p"; }      # a text field of /status
page_message() { curl -s --max-time 15 "$BASE/?t=$TOKEN" | grep -o '<div class="msg">[^<]*' | sed 's/<div class="msg">//'; }
nav_switch() { curl -s -o /dev/null -w '%{http_code}' --max-time 30 --data "on=$1" "$BASE/nav?t=$TOKEN"; }
# Saves the last picture TV Dive itself took of the screen, and checks that it is a real picture.
saw() {
  local file="$OUT/$1.jpg"
  local code
  code=$(curl -s --max-time 15 -o "$file" -w '%{http_code}' "$BASE/shot.jpg?t=$TOKEN")
  if [ "$code" != "200" ]; then bad "no picture for $1 (HTTP $code)"; rm -f "$file"; return; fi
  local magic size
  magic=$(head -c 3 "$file" | od -An -tx1 | tr -d ' \n')
  size=$(stat -c %s "$file")
  if [ "$magic" = "ffd8ff" ] && [ "$size" -gt 6000 ]; then echo "ok: picture $1 is a JPEG of $size bytes"; else bad "picture $1 looks wrong ($magic, $size bytes)"; fi
}
highlight() { echo "$1" | grep -m1 '^- HIGHLIGHT' | tr -d '\r'; }
num() { status | sed -n "s/.*\"$1\":\([0-9]*\).*/\1/p"; }            # a number field of /status
# The test door that only test builds have. usage: debug --data-urlencode "key=value" ...
debug() { curl -s --max-time 180 "$@" "$BASE/debug?t=$TOKEN"; }
reports_form() { curl -s -o /dev/null -w '%{http_code}' --max-time 120 "$@" "$BASE/reports?t=$TOKEN"; }
# What the stand-in for GitHub has received.
GH="$OUT/github"
arrived() { find "$GH/repo" -type f 2>/dev/null | sort | sed "s|$GH/repo/||"; }
count_kind() { ls "$GH"/repo/tv-dive/reports/*/*-"$1"-??.json 2>/dev/null | wc -l | tr -d ' '; }
newest() { ls -t "$GH"/repo/tv-dive/reports/*/*-"$1"-??.json 2>/dev/null | head -1; }
is_jpeg() { [ -f "$1" ] && [ "$(head -c 3 "$1" | od -An -tx1 | tr -d ' \n')" = "ffd8ff" ]; }
# One value out of a JSON file, for example: jget file.json box.version. Empty when it is not there.
jget() {
  python3 - "$1" "$2" <<'PY' 2>/dev/null
import json, sys
value = json.load(open(sys.argv[1], encoding="utf-8"))
for key in sys.argv[2].split("."):
    value = value[key]
print(value)
PY
}
start_fake_github() {
  python3 ci/fake_github.py 8099 "$GH" >> "$OUT/fake-github.log" 2>&1 &
  FAKE=$!
  sleep 1
}

note "Device"
adb wait-for-device
echo "Android $(adb shell getprop ro.build.version.release | tr -d '\r'), API $(adb shell getprop ro.build.version.sdk | tr -d '\r'), $(adb shell getprop ro.product.model | tr -d '\r')"
adb shell wm size | tr -d '\r'
adb logcat -c

note "Install"
adb install -r "$APK" || { echo "install failed"; exit 1; }

note "First launch, before the microphone is allowed"
open_app 5
shot 01-first-launch
front
# The permission question should be on screen. Press OK the way a remote would.
adb shell input keyevent KEYCODE_DPAD_CENTER
sleep 3
shot 02-after-pressing-ok
front
if adb shell dumpsys package "$PKG" | grep -q 'android.permission.RECORD_AUDIO: granted=true'; then
  echo "ok: the microphone was allowed with the remote"
else
  echo "the remote press did not allow the microphone on this image; allowing it with adb instead"
  adb shell am force-stop "$PKG"
  adb shell pm grant "$PKG" android.permission.RECORD_AUDIO
  open_app 5
fi

note "Setup screen"
shot 03-setup
front
TOKEN=$(adb shell run-as "$PKG" cat shared_prefs/tvdive.xml | tr -d '\r' | sed -n 's/.*name="token">\([^<]*\)<.*/\1/p')
if [ -z "$TOKEN" ]; then bad "no setup code was created"; fi
adb forward tcp:8765 tcp:8765 > /dev/null
first=$(status)
echo "status: $first"
expect "setup screen is showing" '"state":"setup"' "$first"
expect "keys start out missing" '"claude_key":false' "$first"
expect "the phone page loads" "200" "$(curl -s -o "$OUT/page.html" -w '%{http_code}' "$BASE/?t=$TOKEN")"
expect "the page has the key form" 'name="claude_key"' "$(cat "$OUT/page.html")"
expect "a wrong code is refused" "403" "$(curl -s -o /dev/null -w '%{http_code}' "$BASE/?t=wrong")"
expect "no code is refused" "403" "$(curl -s -o /dev/null -w '%{http_code}' "$BASE/log")"
sleep 3
echo "mic: $(status | sed -n 's/.*"mic":"\([^"]*\)".*/\1/p')"

note "Save made-up keys (the page should report that neither works)"
code=$(curl -s --max-time 90 -o /dev/null -w '%{http_code}' \
  --data-urlencode "claude_key=sk-ant-made-up-key-for-testing" \
  --data-urlencode "soniox_key=made-up-key-for-testing" \
  --data-urlencode "claude_model=claude-haiku-5-5" \
  --data-urlencode "languages=ur,en" \
  --data-urlencode "mic_type=0" \
  "$BASE/save?t=$TOKEN")
expect "saving redirects back to the page" "303" "$code"
curl -s "$BASE/?t=$TOKEN" > "$OUT/page-after-save.html"
message=$(grep -o '<div class="msg">[^<]*' "$OUT/page-after-save.html" | sed 's/<div class="msg">//')
echo "page says: $message"
expect "the made-up Claude key is reported" "Claude problem" "$message"
expect "the made-up Soniox key is reported" "Soniox problem" "$message"
expect "keys now count as saved" '"claude_key":true' "$(status)"
if grep -q 'made-up' "$OUT/page-after-save.html"; then bad "a key was printed on the page"; else echo "ok: the keys never appear on the page"; fi
sleep 1
shot 04-setup-keys-saved

note "Press OK to listen (the made-up Soniox key should end in a clear message)"
adb shell input keyevent KEYCODE_DPAD_CENTER
sleep 1
shot 05-listening
echo "state right after OK: $(state)"
sleep 11
shot 06-after-listening
after=$(state)
echo "state a few seconds later: $after"
expect "listening ended in a problem message" "error" "$after"

note "A command typed on the phone (the made-up Claude key should end in a clear message)"
say "YouTube kholo"
sleep 1
shot 07-thinking
sleep 6
shot 08-typed-command-result
expect "the typed command ended in a problem message" "error" "$(state)"

note "Actions, run directly"
expect "volume up" "ok: Volume up" "$(act volume '{"action":"up","steps":2}')"
expect "mute" "ok: Muted" "$(act volume '{"action":"mute"}')"
expect "unmute" "ok: Sound back on" "$(act volume '{"action":"unmute"}')"
act show_text '{"said":"آج کیا دن ہے؟","text":"آج پیر ہے، 28 دسمبر۔ Today is Monday."}' > /dev/null
sleep 2
shot 08b-urdu-answer
expect "an answer is on screen" "answer" "$(state)"
expect "unknown app" "failed: I could not find an app" "$(act open_app '{"app":"Definitely Not Installed"}')"
expect "unknown tool" "failed: I don't know how" "$(act launch_rocket '{}')"

expect "pause" "ok: Paused" "$(act media '{"action":"pause"}')"
sleep 2
expect "TV Dive steps aside for media keys" "false" "$(status | sed -n 's/.*"screen_open":\([a-z]*\).*/\1/p')"
open_app 3

result=$(act open_app '{"app":"Settings"}')
echo "open Settings -> $result"
expect "Settings opens" "ok: Opening Settings" "$result"
sleep 4
shot 09-settings-opened
front
adb shell pm list packages | tr -d '\r' | grep -E 'youtube|katniss|tvlauncher|tv.settings' || true
expect "TV Dive got out of the way" "false" "$(status | sed -n 's/.*"screen_open":\([a-z]*\).*/\1/p')"

open_app 3
result=$(act open_app '{"app":"YouTube"}')
echo "open YouTube -> $result"
expect "an installed app opens by its name" "ok: Opening YouTube" "$result"
sleep 3
front

open_app 3
echo "play on YouTube -> $(act play_youtube '{"query":"ARY News live","live":true}')"
sleep 4
shot 10-play-youtube
front

open_app 3
echo "find a title -> $(act find_title '{"title":"Stranger Things"}')"
sleep 4
shot 11-find-title
front

open_app 3
echo "go home -> $(act go_home '{}')"
sleep 3
shot 12-home
front

note "Pressing Back closes the screen"
open_app 3
adb shell input keyevent KEYCODE_BACK
sleep 2
expect "Back closed TV Dive" "false" "$(status | sed -n 's/.*"screen_open":\([a-z]*\).*/\1/p')"

note "Screen control: off until the one-time command has been run"
open_app 3
st=$(status)
echo "status: $st"
expect "screen control starts off" '"nav":false' "$st"
expect "it cannot switch itself on yet" '"nav_can_switch":false' "$st"
curl -s --max-time 15 "$BASE/?t=$TOKEN" > "$OUT/page-nav-before.html"
expect "the page gives the one-time command" "adb shell pm grant dev.tvdive android.permission.WRITE_SECURE_SETTINGS" "$(cat "$OUT/page-nav-before.html")"
expect "the page gives the second command" "adb shell appops set dev.tvdive ACCESS_RESTRICTED_SETTINGS allow" "$(cat "$OUT/page-nav-before.html")"
expect "asking to turn it on answers" "303" "$(nav_switch 1)"
expect "and says what is missing" "one-time command" "$(page_message)"
expect "it is still off" "false" "$(flag nav)"
expect "looking is refused while it is off" "failed: screen control is off" "$(act look '{}')"
expect "pressing is refused while it is off" "failed: screen control is off" "$(act press '{"buttons":["down"]}')"

note "Screen control: the one-time command, the way it is run from a computer"
adb shell pm grant "$PKG" android.permission.WRITE_SECURE_SETTINGS
expect "TV Dive may now switch it on" "true" "$(flag nav_can_switch)"
# A real box holds back apps installed from a file ("restricted settings"). Put the emulator in that state first.
adb shell appops set "$PKG" ACCESS_RESTRICTED_SETTINGS deny 2>&1 | tr -d '\r'
echo "restricted settings: $(adb shell appops get "$PKG" ACCESS_RESTRICTED_SETTINGS 2>&1 | tr -d '\r')"
expect "turning it on answers" "303" "$(nav_switch 1)"
message=$(page_message)
echo "page says: $message"
if [ "$(flag nav)" = "true" ]; then
  echo "note: on this Android, screen control started even while TV Dive was held back"
else
  echo "ok: Android did not start screen control while TV Dive was held back, which is why the second command is needed"
  expect "the page says that it did not start" "did not start screen control" "$message"
  curl -s --max-time 15 "$BASE/?t=$TOKEN" > "$OUT/page-nav-stuck.html"
  expect "the page shows the command that is missing" "adb shell appops set dev.tvdive ACCESS_RESTRICTED_SETTINGS allow" "$(cat "$OUT/page-nav-stuck.html")"
  expect "and still offers Turn on" "Turn on screen control" "$(cat "$OUT/page-nav-stuck.html")"
fi
nav_switch 0 > /dev/null

# The second command.
adb shell appops set "$PKG" ACCESS_RESTRICTED_SETTINGS allow 2>&1 | tr -d '\r'
expect "turning it on answers" "303" "$(nav_switch 1)"
expect "the page says it is on" "Screen control is on" "$(page_message)"
expect "screen control is on" "true" "$(flag nav)"
echo "Android's list of services: $(adb shell settings get secure enabled_accessibility_services | tr -d '\r')"
curl -s --max-time 15 "$BASE/?t=$TOKEN" > "$OUT/page-nav-on.html"
expect "the page shows it is on" 'Status: <b class="ok">On</b>' "$(cat "$OUT/page-nav-on.html")"
expect "the page offers to turn it off" "Turn off screen control" "$(cat "$OUT/page-nav-on.html")"

note "Screen control: it will not press behind its own screen"
result=$(act press '{"buttons":["down"]}')
echo "$result"
expect "pressing with TV Dive's screen open is refused" "TV Dive's own screen is open" "$result"
expect "a made-up button is refused" 'there is no "menu" button' "$(act press '{"buttons":["menu"]}')"

note "Screen control: look at the home screen"
adb shell input keyevent KEYCODE_HOME
sleep 4
front
expect "TV Dive's screen is closed" "false" "$(flag screen_open)"
looked=$(act look '{}')
echo "$looked"
expect "looking names the app on screen" "App on screen:" "$looked"
saw 30-saw-home
shot 30-home-as-adb-sees-it

note "Screen control: press buttons on the home screen"
# Down and then up must move the highlight away and back, whatever rows this home screen happens to show.
first=$(highlight "$looked")
pressed=$(act press '{"buttons":["down"]}')
echo "$pressed"
expect "pressing down is accepted" "Pressed: down." "$pressed"
saw 31-saw-after-down
second=$(highlight "$pressed")
pressed=$(act press '{"buttons":["up"]}')
expect "pressing up is accepted" "Pressed: up." "$pressed"
third=$(highlight "$pressed")
echo "highlight at first:   $first"
echo "highlight after down: $second"
echo "highlight after up:   $third"
if [ -z "$first" ] || [ -z "$second" ]; then
  bad "the home screen's highlight could not be read"
elif [ "$first" != "$second" ] && [ "$third" = "$first" ]; then
  echo "ok: the highlight moved down and back up, and what TV Dive read kept up with it"
else
  bad "what TV Dive read about the highlight did not keep up with the presses"
fi
# Then into the row below and along it, as far as it goes. The pictures show where it ended up.
pressed=$(act press '{"buttons":["down","right","right"]}')
echo "$pressed" | head -12
expect "several presses in one go are accepted" "Pressed: down, right, right." "$pressed"
saw 32-saw-after-right
echo "highlight after down, right, right: $(highlight "$pressed")"
# OK is never pressed in the same go as arrows: the arrow is pressed, OK waits for a look.
held=$(act press '{"buttons":["left","ok"]}')
echo "$held" | head -3
expect "the arrow before ok is pressed" "Pressed: left." "$held"
expect "ok sent together with an arrow is held back" "ok was NOT pressed" "$held"
if echo "$held" | grep -q "Context Menu"; then bad "ok was pressed although it came with an arrow"; else echo "ok: nothing was selected"; fi
pressed=$(act press '{"buttons":["ok"]}')
echo "$pressed" | head -8
expect "ok by itself is pressed" "Pressed: ok." "$pressed"
sleep 2
saw 33-saw-after-ok
front
pressed=$(act press '{"buttons":["back"]}')
expect "pressing back is accepted" "Pressed: back." "$pressed"
adb shell input keyevent KEYCODE_HOME
sleep 3

note "Screen control: places where it never presses"
echo "open Settings -> $(act open_app '{"app":"Settings"}')"
sleep 5
front
result=$(act press '{"buttons":["down","ok"]}')
echo "$result" | head -6
expect "pressing in Settings is refused" "does not press buttons in Settings" "$result"
saw 34-saw-settings
expect "the phone status knows Settings is in front" "settings" "$(field nav_front)"
result=$(act press '{"buttons":["back"]}')
echo "$result" | head -3
expect "back still works there" "Pressed: back." "$result"
sleep 2
front
adb shell input keyevent KEYCODE_HOME
sleep 3

note "Screen control: a typed command with no TV Dive screen open (made-up Claude key)"
say "Abdullah ki profile pe jao"
sleep 1
shot 35-small-panel-thinking
sleep 3
shot 36-small-panel-problem
panel=$(field nav_panel)
echo "the small panel says: $panel"
expect "the small panel reports the problem" "Problem" "$panel"
expect "TV Dive's own screen stayed closed" "false" "$(flag screen_open)"
expect "stop answers" "303" "$(curl -s -o /dev/null -w '%{http_code}' --max-time 15 -X POST "$BASE/stop?t=$TOKEN")"
sleep 1
panel=$(field nav_panel)
if [ -z "$panel" ]; then echo "ok: stop clears the small panel"; else bad "the small panel still shows \"$panel\" after stop"; fi

note "Screen control: a command from TV Dive's own screen is handed over"
open_app 3
say "YouTube kholo"
sleep 5
shot 37-handed-over
expect "TV Dive's own screen closed" "false" "$(flag screen_open)"
expect "the small panel took over" "Problem" "$(field nav_panel)"
sleep 8

note "Screen control: it comes back after the app is stopped"
adb shell am force-stop "$PKG"
sleep 2
echo "Android's list after a forced stop: $(adb shell settings get secure enabled_accessibility_services | tr -d '\r')"
open_app 5
expect "screen control is on again" "true" "$(flag nav)"

note "Screen control: off and on again from the phone"
expect "turning it off answers" "303" "$(nav_switch 0)"
expect "it is off" "false" "$(flag nav)"
expect "turning it on answers" "303" "$(nav_switch 1)"
expect "it is on" "true" "$(flag nav)"
adb shell input keyevent KEYCODE_BACK
sleep 2

note "Reports: off until a repo and a token are given"
start_fake_github
st=$(status)
expect "this is a test build" '"debug":true' "$st"
expect "reports start off" '"reports":false' "$st"
adb shell input keyevent KEYCODE_HOME
sleep 3
say "YouTube kholo"
sleep 7
expect "the command ended in a problem" "Problem" "$(field nav_panel)"
expect "nothing is written down while reports are off" "0" "$(num reports_waiting)"
if [ -z "$(arrived)" ]; then echo "ok: nothing was sent"; else bad "something was sent while reports were off"; fi
expect "a note cannot be left while reports are off" "failed: " "$(act leave_note '{"note":"reports are off"}')"
curl -s -o /dev/null --max-time 15 -X POST "$BASE/stop?t=$TOKEN"

note "Reports: a wrong token is explained, and the report waits on the box"
code=$(reports_form --data-urlencode "reports_repo=https://github.com/test/reports/" --data-urlencode "reports_token=wrong-token" \
  --data-urlencode "caretaker=Abdullah" --data-urlencode "reports_api=http://10.0.2.2:8099")
expect "saving answers" "303" "$code"
message=$(page_message)
echo "page says: $message"
expect "the page says the token was refused" "did not accept the token" "$message"
expect "reports count as on" "true" "$(flag reports)"
expect "the test report waits on the box" "1" "$(num reports_waiting)"
curl -s --max-time 15 "$BASE/?t=$TOKEN" > "$OUT/page-reports.html"
expect "the pasted address was tidied" 'value="test/reports"' "$(cat "$OUT/page-reports.html")"
expect "the page shows reports are on" 'Turn off reports' "$(cat "$OUT/page-reports.html")"
if grep -q 'wrong-token' "$OUT/page-reports.html"; then bad "the token was printed on the page"; else echo "ok: the token never appears on the page"; fi
if [ -z "$(arrived)" ]; then echo "ok: the stand-in for GitHub took nothing with the wrong token"; else bad "something got in with the wrong token"; fi
expect "a repo that is not owner/name is refused" "303" "$(reports_form --data-urlencode "reports_repo=not a repo")"
expect "and the page says so" "should look like" "$(page_message)"
expect "the saved repo is still there" 'value="test/reports"' "$(curl -s --max-time 15 "$BASE/?t=$TOKEN")"

note "Reports: with the right token, the test report and the first check-in arrive"
code=$(reports_form --data-urlencode "reports_token=test-token")
expect "saving answers" "303" "$code"
message=$(page_message)
echo "page says: $message"
expect "the page says it was sent" "Sent" "$message"
expect "nothing is waiting any more" "0" "$(num reports_waiting)"
report=$(newest test)
if [ -n "$report" ]; then
  echo "ok: a test report arrived: ${report#$GH/repo/}"
  cat "$report"; echo
  expect "it says what it is" "test" "$(jget "$report" kind)"
  expect "it names the version" "${VERSION_NAME:-0.}" "$(jget "$report" box.version)"
  expect "it knows screen control is on" "True" "$(jget "$report" box.screen_control)"
  picture=$(jget "$report" picture)
  if [ -n "$picture" ] && is_jpeg "$(dirname "$report")/$picture"; then
    echo "ok: its picture of the screen arrived too ($(stat -c %s "$(dirname "$report")/$picture") bytes)"
    cp "$(dirname "$report")/$picture" "$OUT/40-report-test-picture.jpg"
  else
    bad "the test report has no picture"
  fi
else
  bad "no test report arrived"
fi
# The first check-in tries both keys, so it takes a little longer.
checkin=""
for i in $(seq 1 40); do
  checkin=$(ls "$GH"/repo/tv-dive/checkins/*.json 2>/dev/null | head -1)
  [ -n "$checkin" ] && break
  sleep 2
done
if [ -n "$checkin" ]; then
  echo "ok: the first check-in arrived: ${checkin#$GH/repo/}"
  cat "$checkin"; echo
  expect "it is a check-in" "checkin" "$(jget "$checkin" kind)"
  expect "it reports the made-up Claude key" "Claude problem" "$(jget "$checkin" claude)"
  expect "it reports the made-up Soniox key" "Soniox problem" "$(jget "$checkin" soniox)"
  expect "it says updates cannot install by themselves yet" "False" "$(jget "$checkin" can_install_updates)"
  expect "it says automatic updates are wanted" "True" "$(jget "$checkin" auto_update)"
  commands=$(jget "$checkin" since_last_checkin.commands)
  if [ "${commands:-0}" -ge 1 ]; then echo "ok: it counted $commands commands"; else bad "the check-in counted no commands"; fi
  presses=$(jget "$checkin" since_last_checkin.button_presses)
  if [ "${presses:-0}" -ge 1 ]; then echo "ok: it counted $presses presses of the button"; else bad "the check-in counted no presses of the button"; fi
  problems=$(jget "$checkin" since_last_checkin.problems)
  if [ "${problems:-0}" -ge 1 ]; then echo "ok: it counted $problems problems"; else bad "the check-in counted no problems"; fi
else
  bad "no check-in arrived"
fi
sleep 2
expect "the box remembers the day it checked in" "20" "$(field checkin_day)"

note "Reports: a command that goes wrong is reported, with what was said and a picture"
adb shell input keyevent KEYCODE_HOME
sleep 3
before=$(count_kind error)
say "Abdullah ki profile pe jao"
sleep 8
shot 41-problem-while-reports-are-on
expect "the person at the TV still sees the problem" "Problem" "$(field nav_panel)"
sleep 3
after=$(count_kind error)
if [ "$after" -gt "$before" ]; then
  report=$(newest error)
  echo "ok: an error report arrived: ${report#$GH/repo/}"
  cat "$report"; echo
  expect "it has what was said" "Abdullah ki profile pe jao" "$(jget "$report" said)"
  expect "it has the error" "Claude did not accept the API key" "$(jget "$report" detail)"
  expect "it names the app on screen" "launcher" "$(jget "$report" app_on_screen)"
  expect "it has the command from before, and how that one ended" "YouTube kholo" "$(jget "$report" earlier)"
  picture=$(jget "$report" picture)
  if [ -n "$picture" ] && is_jpeg "$(dirname "$report")/$picture"; then
    echo "ok: the picture of the screen arrived with it"
    cp "$(dirname "$report")/$picture" "$OUT/41-report-error-picture.jpg"
  else
    bad "the error report has no picture"
  fi
else
  bad "no error report arrived"
fi

note "Reports: the same problem is not sent again right away"
before=$(count_kind error)
say "Abdullah ki profile pe jao"
sleep 9
expect "the second one was shown on the TV too" "Problem" "$(field nav_panel)"
expect "but not sent a second time" "$before" "$(count_kind error)"
expect "and nothing is left waiting" "0" "$(num reports_waiting)"
curl -s -o /dev/null --max-time 15 -X POST "$BASE/stop?t=$TOKEN"

note "Reports: leaving a note for the person who looks after the TV"
adb shell input keyevent KEYCODE_HOME
sleep 2
result=$(act leave_note '{"note":"yeh theek kaam nahi kar raha"}')
echo "$result"
expect "the note is taken" "ok: " "$result"
expect "the answer names the person" "Abdullah" "$result"
sleep 5
report=$(newest note)
if [ -n "$report" ]; then
  echo "ok: the note arrived: ${report#$GH/repo/}"
  expect "it carries the words" "yeh theek kaam nahi kar raha" "$(jget "$report" detail)"
  if is_jpeg "$(dirname "$report")/$(jget "$report" picture)"; then echo "ok: with a picture of the screen"; else bad "the note has no picture"; fi
else
  bad "no note arrived"
fi

expect "the words for the person at the TV can be shown" "shown" "$(debug --data-urlencode "show_note=1")"
sleep 1
shot 43-note-taken-on-the-tv
expect "the TV says that the note was taken" "Abdullah will be told" "$(status)"
sleep 1

note "Reports: a picture of Settings is never sent"
echo "open Settings -> $(act open_app '{"app":"Settings"}')"
sleep 5
front
expect "a note can still be left from there" "ok: " "$(act leave_note '{"note":"written while Settings was open"}')"
sleep 5
report=$(newest note)
expect "that note arrived" "while Settings was open" "$(jget "$report" detail)"
if [ -n "$(jget "$report" picture)" ]; then bad "a picture of Settings was sent"; else echo "ok: no picture of Settings was sent"; fi
if [ -n "$(jget "$report" screen_labels)" ]; then bad "the words on the Settings screen were sent"; else echo "ok: nor the words on that screen"; fi
expect "the report says why there is no picture" "left out" "$(jget "$report" picture_note)"
adb shell input keyevent KEYCODE_HOME
sleep 3

note "Reports: nothing is lost while GitHub cannot be reached"
kill "$FAKE" 2>/dev/null
wait "$FAKE" 2>/dev/null
expect "a note is still taken" "ok: " "$(act leave_note '{"note":"written while GitHub was away"}')"
sleep 6
expect "it waits on the box" "1" "$(num reports_waiting)"
expect "the phone page says why" "could not be reached" "$(curl -s --max-time 15 "$BASE/?t=$TOKEN")"
start_fake_github
echo "upkeep -> $(debug --data-urlencode "upkeep=1" --data-urlencode "hour=14")"
expect "it was sent once GitHub was back" "0" "$(num reports_waiting)"
expect "and it arrived" "while GitHub was away" "$(jget "$(newest note)" detail)"

note "Reports: a crash is written down and sent after the restart"
debug --data-urlencode "crash=1" > /dev/null
sleep 5
adb logcat -d > "$OUT/logcat-crash-made-on-purpose.txt" 2>/dev/null
if grep -q 'A crash made on purpose' "$OUT/logcat-crash-made-on-purpose.txt"; then echo "ok: the test crash happened"; else bad "the test crash did not happen"; fi
# From here on the system log starts fresh, so the crash check at the end only sees crashes nobody asked for.
adb logcat -c
shot 42-after-the-test-crash
adb shell input keyevent KEYCODE_BACK
sleep 1
open_app 5
adb shell input keyevent KEYCODE_BACK
sleep 2
adb shell input keyevent KEYCODE_HOME
sleep 2
expect "the app runs again" '"version"' "$(status)"
echo "upkeep -> $(debug --data-urlencode "upkeep=1" --data-urlencode "hour=14")"
report=$(newest crash)
if [ -n "$report" ]; then
  echo "ok: the crash report arrived: ${report#$GH/repo/}"
  expect "it says what crashed" "made on purpose" "$(jget "$report" detail)"
else
  bad "no crash report arrived"
fi
expect "screen control is on again after the crash" "true" "$(flag nav)"

note "Reports: nothing secret was sent"
if grep -r -l -e 'made-up' -e 'test-token' -e 'wrong-token' -e "$TOKEN" "$GH/repo" 2>/dev/null; then
  bad "a key, a token or the setup code is in what was sent"
else
  echo "ok: no key, no token and no setup code in anything that was sent"
fi
echo "everything that arrived:"
arrived
echo "requests the stand-in for GitHub saw:"
cat "$GH/requests.log"

note "Upkeep: Android's own scheduler has the hourly job"
jobs=$(adb shell dumpsys jobscheduler 2>/dev/null | grep -m2 'dev.tvdive/.UpkeepJob' | tr -d '\r')
echo "$jobs"
expect "the job is known to Android" "UpkeepJob" "$jobs"
adb shell cmd jobscheduler run -f "$PKG" 7301 2>&1 | tr -d '\r'
sleep 10
ran=$(curl -s --max-time 10 "$BASE/log?t=$TOKEN" | grep -F '[upkeep] scheduler:' | tail -1)
echo "$ran"
expect "Android's scheduler ran the upkeep" "scheduler:" "$ran"

if [ -n "${ANTHROPIC_API_KEY:-}" ]; then
  note "With the real Claude key: typed commands"
  open_app 3
  curl -s --max-time 90 -o /dev/null --data-urlencode "claude_key=$ANTHROPIC_API_KEY" \
    ${SONIOX_API_KEY:+--data-urlencode "soniox_key=$SONIOX_API_KEY"} "$BASE/save?t=$TOKEN"
  curl -s "$BASE/?t=$TOKEN" | grep -o '<div class="msg">[^<]*' | sed 's/<div class="msg">//'
  n=40
  for command in "aaj kya din hai?" "آواز تھوڑی کم کرو" "screen pe kya hai?" "neeche jao" "Settings kholo"; do
    adb shell input keyevent KEYCODE_HOME
    sleep 2
    open_app 3
    say "$command"
    sleep 14
    shot "$n-real-key"
    echo "\"$command\" -> small panel: $(field nav_panel)"
    n=$((n + 1))
    sleep 4
  done
else
  note "No real Claude key in this run, so commands were only checked with a made-up key"
fi

note "App log"
open_app 2
curl -s --max-time 10 "$BASE/log?t=$TOKEN" > "$OUT/app-log.txt"
cat "$OUT/app-log.txt"

note "Update: the first time, Android asks on the TV"
# The build job has published this run's release build under its own version, signed with the same key as
# this test build. The test door tells the app that this is a new version, so it updates to it.
APK_URL="https://github.com/${GITHUB_REPOSITORY:-aybidi/tv-dive}/releases/download/v${VERSION_NAME:-0}/tv-dive.apk"
echo "release build: $APK_URL"
updated() { adb shell dumpsys package "$PKG" | grep -m1 lastUpdateTime | tr -d '\r '; }
before=$(updated)
debug --data-urlencode "latest=9.9.9" --data-urlencode "apk=$APK_URL" --data-urlencode "quiet=1" > /dev/null
curl -s --max-time 15 "$BASE/?t=$TOKEN" > "$OUT/page-update.html"
expect "the page shows the new version" "Version 9.9.9 is ready" "$(cat "$OUT/page-update.html")"
expect "the page says automatic updates are on" 'Automatic updates: <b class="ok">On</b>' "$(cat "$OUT/page-update.html")"
expect "the page says what is still needed" "has not been told yet" "$(cat "$OUT/page-update.html")"
expect "Android has not been told yet" "false" "$(flag can_install)"
adb shell input keyevent KEYCODE_HOME
sleep 2
expect "without TV Dive on the TV, the button asks for it first" "303" "$(curl -s -o /dev/null -w '%{http_code}' --max-time 20 -X POST "$BASE/update?t=$TOKEN")"
expect "and says so" "Open TV Dive on the TV first" "$(page_message)"
open_app 3
curl -s -o /dev/null --max-time 20 -X POST "$BASE/update?t=$TOKEN"
sleep 9
shot 13-update-question
front
adb logcat -d | grep 'TvDive' | grep -F '[update]' | tail -4
adb shell input keyevent KEYCODE_BACK
sleep 2
adb shell input keyevent KEYCODE_HOME
sleep 3
expect "saying no on the TV leaves the old version in place" "$before" "$(updated)"

note "Update: by itself, only at night, and only once Android allows it"
debug --data-urlencode "quiet=1" > /dev/null
out=$(debug --data-urlencode "upkeep=1" --data-urlencode "hour=14")
echo "at two in the afternoon -> $out"
expect "by day it waits for the night" "waiting for the night" "$out"
expect "nothing was installed" "$before" "$(updated)"
reports_before=$(count_kind update)
out=$(debug --data-urlencode "upkeep=1" --data-urlencode "hour=3")
echo "at three at night, before Android allows it -> $out"
expect "at night it says what is missing" "has not been told yet" "$out"
expect "nothing was installed" "$before" "$(updated)"
sleep 5
if [ "$(count_kind update)" -gt "$reports_before" ]; then
  echo "ok: a report about the update that could not go in arrived"
  expect "it says what to do" "say yes on the TV" "$(jget "$(newest update)" detail)"
else
  bad "no report about the update arrived"
fi
expect "no question was put on the TV in the night" "false" "$(flag screen_open)"
out=$(debug --data-urlencode "upkeep=1" --data-urlencode "hour=3")
echo "the same night again -> $out"
expect "it does not try the same version over and over" "tried a short while ago" "$out"

# What the person does once, with the remote: tell Android that TV Dive may install apps.
adb shell appops set "$PKG" REQUEST_INSTALL_PACKAGES allow
expect "Android has been told now" "true" "$(flag can_install)"
# Turned off for the rest of the run: after the update the app is the released build, which only knows the real GitHub.
expect "turning reports off answers" "303" "$(curl -s -o /dev/null -w '%{http_code}' --max-time 15 -X POST "$BASE/reports_off?t=$TOKEN")"
expect "reports are off" "false" "$(flag reports)"
expect "turning automatic updates off answers" "303" "$(curl -s -o /dev/null -w '%{http_code}' --max-time 15 --data "on=0" "$BASE/auto?t=$TOKEN")"
# "was" stands in for the older version a real box would be coming from.
debug --data-urlencode "retry=1" --data-urlencode "quiet=1" --data-urlencode "was=0.0.1" > /dev/null
out=$(debug --data-urlencode "upkeep=1" --data-urlencode "hour=3")
echo "at night with automatic updates turned off -> $out"
expect "turned off means off" "Automatic updates are off" "$out"
expect "nothing was installed" "$before" "$(updated)"
curl -s -o /dev/null --max-time 15 --data "on=1" "$BASE/auto?t=$TOKEN"
expect "automatic updates are on again" "true" "$(flag auto_update)"

adb shell input keyevent KEYCODE_HOME
sleep 2
shot 14-before-the-night-update
# The app is replaced while it answers this, so the answer may be cut off.
out=$(debug --data-urlencode "upkeep=1" --data-urlencode "hour=3" || true)
echo "at three at night -> $out"
changed=no
for i in $(seq 1 30); do
  sleep 3
  if [ "$(updated)" != "$before" ]; then changed=yes; break; fi
done
adb logcat -d | grep 'TvDive' | grep -F '[update]' | tail -8
if [ "$changed" = "yes" ]; then
  echo "ok: the new version went in by itself ($before -> $(updated))"
else
  bad "the update was not installed"
fi
shot 15-after-the-night-update
front
# Nobody opens TV Dive here. It has to come back by itself.
after_update=""
for i in $(seq 1 20); do
  after_update=$(status)
  [ -n "$after_update" ] && break
  sleep 2
done
echo "status after the update: $after_update"
expect "TV Dive came back by itself after the update" '"version"' "$after_update"
expect "it is the released build now" '"debug":false' "$after_update"
expect "nothing was put on the TV for it" '"screen_open":false' "$after_update"
expect "the keys survived the update" '"claude_key":true' "$after_update"
expect "screen control survived the update" '"nav":true' "$after_update"
expect "it remembers the version it came from" '"previous_version":"0.0.1"' "$after_update"
expect "it says that it was updated" "Updated from version" "$after_update"
expect "the released build has no test door" "404" "$(curl -s -o /dev/null -w '%{http_code}' --max-time 15 -X POST "$BASE/debug?t=$TOKEN")"
jobs=$(adb shell dumpsys jobscheduler 2>/dev/null | grep -m2 'dev.tvdive/.UpkeepJob' | tr -d '\r')
expect "the hourly job is in place again" "UpkeepJob" "$jobs"
open_app 4
expect "the button on the remote still opens it" '"screen_open":true' "$(status)"
adb shell input keyevent KEYCODE_BACK
sleep 2
curl -s --max-time 10 "$BASE/log?t=$TOKEN" > "$OUT/app-log-after-update.txt"
echo "the app's own log since the update:"
cat "$OUT/app-log-after-update.txt"
kill "$FAKE" 2>/dev/null
adb shell am force-stop "$PKG"

note "Crash check"
adb logcat -d > "$OUT/logcat.txt" 2>/dev/null
if grep -A 25 'FATAL EXCEPTION' "$OUT/logcat.txt" | grep -q "$PKG"; then
  grep -B 2 -A 30 'FATAL EXCEPTION' "$OUT/logcat.txt" | head -80
  bad "the app crashed"
else
  echo "ok: no crash in the system log"
fi
grep -E 'TvDive' "$OUT/logcat.txt" | tail -5

echo
if [ "$failures" -gt 0 ]; then
  echo "SMOKE TEST: $failures check(s) failed"
  exit 1
fi
echo "SMOKE TEST: all checks passed"
