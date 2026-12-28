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
- type a command instead of saying it (handy for testing)
- update the app on the TV to the newest build
- read the app's log when something goes wrong

Anyone on your Wi-Fi who has the full address (it contains a random code) can open this page. The page is not encrypted, so only use it on your home network.

## How it works

1. `Mic` records from the box's microphone.
2. `SonioxClient` streams the sound to Soniox and gets words back as you speak (Urdu and English, mixed is fine).
3. `Brain` sends the words to Claude with a short list of tools: open an app, play on YouTube, search, media keys, volume, home.
4. `Actions` runs what Claude picked. If Claude answers in words instead, the answer is shown on screen.

Your voice goes to Soniox and the text goes to Anthropic. The keys are stored on the box only. Nothing else is collected.

## Not done yet

- Talking into the remote's own microphone button. That button belongs to Google Assistant unless a setting is changed with a computer once.
- Moving around inside apps (for example picking a profile in Netflix). This needs the accessibility permission, which also needs a computer once.
- Seeing what is on screen.

## Things that still need a real test on the box

The app is tested on an Android TV emulator in CI, which cannot check these:

- that the 2026 onn 4K Pro lets a normal app use its built-in microphones
- how well Urdu is heard from the couch while the TV is playing
- whether volume commands reach the Samsung TV (this depends on HDMI-CEC)

## Build

Every push to `main` or a `claude/*` branch runs `.github/workflows/build.yml`. It runs the unit tests, builds the app, publishes it as the latest release, and walks through the app on an Android TV emulator (`ci/smoke.sh`).

To build on a computer: install JDK 17 and the Android SDK, then run `./gradlew assembleDebug`.

### Signing

Android only installs an update over an existing app if both are signed with the same key. To keep that working without any setup, CI signs with `signing/shared.p12`, a key that is stored in this public repo. That is fine for a personal app that you install yourself from this repo, but it means the signature does not prove a build came from here.

To use a private key instead, add these repository secrets: `KEYSTORE_B64` (the keystore file, base64), `KEYSTORE_PASSWORD`, `KEY_ALIAS`, `KEY_PASSWORD`. After switching keys, uninstall the app once before installing the new build.

### Optional secrets for more testing

If `ANTHROPIC_API_KEY` and `SONIOX_API_KEY` are set as repository secrets, CI also checks that Claude understands a few Urdu and English commands and that the Soniox key is accepted.
