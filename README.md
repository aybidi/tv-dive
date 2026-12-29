# TV Dive

Press a button on the remote, say what you want in Urdu or English, and the TV does it.

TV Dive is a small Android TV / Google TV app. It listens, turns speech into text with Soniox, asks Claude what you meant, and then does it on the TV. It was built for a Walmart onn 4K Pro box plugged into a Samsung TV, but it should run on any Google TV box.

## What works in this version

- Open an app: "Netflix kholo", "open YouTube"
- Play something on YouTube: "ARY News laga do", "play Coke Studio Pasoori"
- Look up a film or series with the TV's own search: "Stranger Things dhundo"
- Pause, play, next, rewind
- Volume up, down, mute
- Ask a question and read the answer on screen: "aaj kya din hai?"
- Ask for something without naming it: "koi nayab kisam ki videos dekhao", "kuch acha lagao". Claude picks one specific thing instead of searching for your words. It goes by the notes you wrote about what your family likes (on the phone page) and by the last ten things searched for or played, and it avoids repeating those.
- With screen control turned on (see below): look at the screen and work the remote for you, step by step. "Abdullah ki profile pe jao", "neeche jao", "screen pe kya hai?"

You speak to the box itself (it has microphones built in), not into the remote.

## What you need

- A Google TV or Android TV box with a microphone (the onn 4K Pro has one, with a switch on the side)
- A Claude API key from console.anthropic.com
- A Soniox API key from console.soniox.com
- A phone on the same Wi-Fi, for setup

## Install

1. On the box, install the **Downloader** app (by AFTVnews) from the Play Store.
2. Open Downloader and enter this address:

   `https://github.com/aybidi/tv-dive/releases/latest/download/tv-dive.apk`

   Typing that with the remote is slow. The Google TV app on your phone has a remote with a keyboard, so you can paste it instead.

3. When the download finishes, choose **Install**. The first time, the box asks you to allow Downloader to install apps. Choose **Settings** and turn it on for Downloader.
   - If it does not ask: go to Settings > System > About and press "Android TV OS build" seven times. Then go to Settings > Apps > Security & restrictions > Unknown sources and allow Downloader.
4. Choose **Open**.

To update later, open the phone page (see below) and tap **Update the TV app**. The first time, the TV asks you to allow TV Dive to install apps. Or download the same address again with Downloader. Either way your keys stay saved.

## Set up

1. TV Dive shows a QR code. Scan it with your phone (same Wi-Fi).
2. On the phone page, paste the two keys and tap **Save and test keys**. The page tells you whether each key works.
3. The TV asks to use the microphone. Allow it. The bar on the setup screen should move when you talk.
4. Press **OK** on the remote and say something.
5. Make the star button open TV Dive: hold the star button on the remote for a few seconds and pick TV Dive. (Or: Settings > Remotes & accessories > Set up remote buttons > Customizable button.)

From then on: press star, speak, done.

## Screen control

Without it, TV Dive can open things but cannot see the screen or move around inside an app. With it, TV Dive takes a picture of the screen, asks Claude what to press, presses it, and looks again, until the job is done. A small panel at the bottom of the screen shows what it is doing. To stop it, press the TV Dive button again.

It is off until you turn it on, and turning it on needs a computer once. Android calls this kind of feature an accessibility service, and it holds back apps that were installed from a file, so the first switch has to come from outside the box.

**On the TV**

1. Settings > System > About. Go down to **Android TV OS build** and press OK 7 times.
2. Settings > System > Developer options > **Wireless debugging**. Turn it on, then open **Pair device with pairing code** and leave it on screen. It shows an address, a port and a six-digit code.

**On the computer** (same Wi-Fi)

3. Download **SDK Platform-Tools** from developer.android.com/tools/releases/platform-tools and unzip it.
4. Open a terminal in that folder and run these four lines. Use the address, ports and code that the TV shows. The pairing screen and the main Wireless debugging screen show different ports.

   ```
   adb pair BOX-ADDRESS:PAIRING-PORT
   adb connect BOX-ADDRESS:PORT
   adb shell pm grant dev.tvdive android.permission.WRITE_SECURE_SETTINGS
   adb shell appops set dev.tvdive ACCESS_RESTRICTED_SETTINGS allow
   ```

   On a Mac or in PowerShell, type `./adb` instead of `adb`.

**Back on the phone page**

5. Reload the page and tap **Turn on screen control**.
6. On the TV, turn Wireless debugging off again. TV Dive does not need it after this.

If the box has no Wireless debugging in the list, it runs an older Android. Turn on **USB debugging** instead, skip the `adb pair` line, and use `adb connect BOX-ADDRESS:5555`. On Android 12 the last command prints an error, which is fine. Pressing buttons in every app needs Android 13 or newer, so update the box first if you can (Settings > System > About > System update).

### What it will not do

These limits are checked by the app itself, whatever Claude asks for:

- It does not press buttons in Settings, the Play Store, Google sign-in screens or system dialogs. Only Back works there.
- It presses OK only by itself, after a picture has shown where the highlight is. OK sent together with arrows is left out.
- It does not press OK on a screen that has a password or PIN box.
- It does not press OK on an item whose label says buy, rent, subscribe, pay, install, delete, sign in or sign out, or shows a price. It leaves the highlight there for you.

Some apps, YouTube among them, do not share their labels with other apps. There the third limit rests on Claude's instructions and on what it sees in the picture, not on a check in the app.

While screen control is on, each command sends a picture of the TV screen to Anthropic along with your words. With it off, no picture is ever taken.

## Remote keys

| Key | What it does |
| --- | --- |
| Star | Open TV Dive and start listening. Press again when you are done talking. |
| OK | Done talking, or ask again |
| Back | Cancel and close |
| Up | Open the setup screen |

It also stops listening by itself when you stop talking.

## The phone page

The address is shown on the setup screen. It lets you:

- change the keys, the Claude model, the languages and the microphone
- write a few lines about what your family likes to watch, one line per person if you like
- type a command instead of saying it (handy for testing)
- turn screen control on and off, stop a running command, and see the last picture TV Dive took of the screen
- update the app on the TV to the newest build
- read the app's log when something goes wrong

Anyone on your Wi-Fi who has the full address (it contains a random code) can open this page. The page is not encrypted, so only use it on your home network.

## How it works

1. `Mic` records from the box's microphone.
2. `SonioxClient` streams the sound to Soniox and gets words back as you speak (Urdu and English, mixed is fine).
3. `Brain` sends the words to Claude with a short list of tools: open an app, play on YouTube, search, media keys, volume, home.
4. `Actions` runs what Claude picked. If Claude answers in words instead, the answer is shown on screen.
5. With screen control on, Claude also gets `look` and `press`. `AgentLoop` keeps the exchange going: every look or press sends Claude a fresh picture and gives it another turn, up to 20 turns. The conversation is only ever added to, because Claude's thinking is tied to the exact conversation it was produced in and the API rejects a request whose earlier part has changed. `NavService` is the part that takes the pictures and presses the buttons.

Your voice goes to Soniox and the text goes to Anthropic, together with your notes and the list of the last ten things searched for or played. With screen control on, so do pictures of the screen. The keys, the notes and that list are stored on the box only. Nothing else is collected.

## Not done yet

- Talking into the remote's own microphone button. That button belongs to Google Assistant unless a setting is changed with a computer once.
- Correcting it by voice while it is working. For now, press the TV Dive button to stop it and speak again.
- Pointing at things on screen.

## Things that still need a real test on the box

The app is tested on an Android TV emulator in CI, which cannot check these:

- that the 2026 onn 4K Pro lets a normal app use its built-in microphones
- how well Urdu is heard from the couch while the TV is playing
- whether volume commands reach the Samsung TV (this depends on HDMI-CEC)
- how well Claude finds its way around real apps with screen control. The emulator test checks that looking and pressing work and that the limits hold, but it has no Claude key and no YouTube account.

## Build

Every push to `main` or a `claude/*` branch runs `.github/workflows/build.yml`. It runs the unit tests, builds the app and walks through it on an Android TV emulator (`ci/smoke.sh`). Pushes to `main` and `claude/first-build` are published as the latest release, which is what the box updates itself from. Other branches are published as pre-releases.

To build on a computer: install JDK 17 and the Android SDK, then run `./gradlew assembleDebug`.

### Signing

Android only installs an update over an existing app if both are signed with the same key. To keep that working without any setup, CI signs with `signing/shared.p12`, a key that is stored in this public repo. That is fine for a personal app that you install yourself from this repo, but it means the signature does not prove a build came from here.

Screen control gives the app more reach, so a private key is the better choice once you rely on it. To use one, add these repository secrets: `KEYSTORE_B64` (the keystore file, base64), `KEYSTORE_PASSWORD`, `KEY_ALIAS`, `KEY_PASSWORD`. After switching keys, uninstall the app once before installing the new build.

### Optional secrets for more testing

If `ANTHROPIC_API_KEY` and `SONIOX_API_KEY` are set as repository secrets, CI also checks that Claude understands a few Urdu and English commands, that it can pick a profile from a picture of a made-up "Who's watching?" screen, and that the Soniox key is accepted.
