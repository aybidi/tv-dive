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

if [ -n "${ANTHROPIC_API_KEY:-}" ]; then
  note "With the real Claude key: typed commands"
  open_app 3
  curl -s --max-time 90 -o /dev/null --data-urlencode "claude_key=$ANTHROPIC_API_KEY" \
    ${SONIOX_API_KEY:+--data-urlencode "soniox_key=$SONIOX_API_KEY"} "$BASE/save?t=$TOKEN"
  curl -s "$BASE/?t=$TOKEN" | grep -o '<div class="msg">[^<]*' | sed 's/<div class="msg">//'
  n=20
  for command in "aaj kya din hai?" "آواز تھوڑی کم کرو" "Settings kholo"; do
    open_app 3
    say "$command"
    sleep 9
    shot "$n-real-key"
    echo "\"$command\" -> state $(state)"
    n=$((n + 1))
  done
else
  note "No real Claude key in this run, so commands were only checked with a made-up key"
fi

note "App log"
open_app 2
curl -s --max-time 10 "$BASE/log?t=$TOKEN" > "$OUT/app-log.txt"
cat "$OUT/app-log.txt"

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
