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

if [ "${NEWEST:-true}" = "true" ]; then
note "Update itself from the newest release"
# The build job has already published this run's release build, signed with the same key as this debug build.
updated() { adb shell dumpsys package "$PKG" | grep -m1 lastUpdateTime | tr -d '\r '; }
before=$(updated)
curl -s --max-time 15 "$BASE/?t=$TOKEN" | grep -o 'The TV has version[^<]*' || bad "the phone page does not show the version"

# First try, the way it goes on a new box: Android has not yet been told that TV Dive may install apps.
open_app 3
curl -s -o /dev/null --max-time 20 -X POST "$BASE/update?t=$TOKEN"
sleep 9
shot 13-update-question
front
adb logcat -d | grep 'TvDive' | grep -F '[update]' | tail -4
adb shell input keyevent KEYCODE_BACK
sleep 2
adb shell input keyevent KEYCODE_HOME
sleep 2
if [ "$(updated)" != "$before" ]; then echo "note: the first try already installed the update"; before=$(updated); fi

# Second try, after the user has allowed it.
adb shell appops set "$PKG" REQUEST_INSTALL_PACKAGES allow
open_app 3
expect "the update request is accepted" "303" "$(curl -s -o /dev/null -w '%{http_code}' --max-time 20 -X POST "$BASE/update?t=$TOKEN")"
changed=no
for i in $(seq 1 15); do
  sleep 3
  if [ "$(updated)" != "$before" ]; then changed=yes; break; fi
done
shot 14-after-update
adb logcat -d | grep 'TvDive' | grep -F '[update]' | tail -8
if [ "$changed" = "yes" ]; then
  echo "ok: Android installed the update ($before -> $(updated))"
else
  bad "the update was not installed"
fi
open_app 4
after_update=$(status)
echo "status after the update: $after_update"
expect "the app runs after the update" '"screen_open":true' "$after_update"
expect "the keys survived the update" '"claude_key":true' "$after_update"
expect "screen control survived the update" '"nav":true' "$after_update"
else
note "This is a trial build, so the newest release is older than it. Skipping the update check."
fi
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
