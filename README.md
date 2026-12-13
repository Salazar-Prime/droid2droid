<p align="center">
  <img src="docs/icon.png" width="144" alt="Droid2Droid icon: a small phone inside a larger one, in mint on dark green glass, with a gold touch dot">
</p>

<h1 align="center">Droid2Droid</h1>

<p align="center">
  <img
    src="https://readme-typing-svg.demolab.com?font=SF+Mono&amp;size=20&amp;duration=2800&amp;pause=900&amp;color=2F6B5D&amp;center=true&amp;vCenter=true&amp;width=720&amp;lines=See+and+control+another+Android+phone+from+yours.;Pair+once+with+a+six-digit+code.+No+computer+needed."
    alt="See and control another Android phone from yours."
  >
</p>

<p align="center">
  <img src="https://img.shields.io/badge/status-early-2f6b5d" alt="Early">
  <img src="https://img.shields.io/badge/Android-10%2B-1f2937" alt="Android 10 or newer">
  <img src="https://img.shields.io/badge/connection-Wi--Fi-1f2937" alt="Works over Wi-Fi">
  <img src="https://img.shields.io/badge/scrcpy-3.3.4-1f2937" alt="scrcpy 3.3.4">
  <img src="https://img.shields.io/badge/language-Java-e76f00" alt="Java">
</p>

<p align="center"><a href="#build">Build it from source</a></p>

Droid2Droid shows another Android phone's screen on your phone and lets you control it by touch, over Wi‑Fi. It does on a phone what `adb` and [scrcpy](https://github.com/Genymobile/scrcpy) do on a computer, with no computer involved: the app speaks ADB over Wi‑Fi itself, including pairing with a six‑digit code, and starts the scrcpy server on the other phone. No app is installed on the other phone.

Your phone needs Android 10 or newer. The other phone needs **Wireless debugging** (Android 11 or newer), and both must be on the same Wi‑Fi. The automated checks run on Android 14 emulators; see [Limits](#limits). This project is not affiliated with scrcpy or Genymobile.

## Mirror

<p align="center">
  <img src="docs/screenshots/mirror.png" width="270" alt="Another phone's home screen filling the whole display, with a small round floating button at the right edge">
  &nbsp;&nbsp;
  <img src="docs/screenshots/controls.png" width="270" alt="The floating button's menu open: Power button, Volume up, Volume down, Rotate, Turn its screen off, Stop mirroring">
</p>

Tap a saved phone. The picture fills the screen and touches on it go to the other phone, so its own navigation and its on-screen keyboard work as they do on the phone itself.

A small floating button holds what touch cannot reach. Drag it to move it; it rests against the nearer side and stays where you leave it.

| In the menu | What it does on the other phone |
| :--- | :--- |
| **Power button** | Presses its power button |
| **Volume up**, **Volume down** | Changes its volume |
| **Rotate** | Turns its screen. This holds while its auto-rotate is off; with it on, the phone turns back to match how it is being held |
| **Turn its screen off** | Darkens its display while mirroring continues |
| **Stop mirroring** | Ends the session; the scrcpy server on the other phone exits with it |

Your phone's status and navigation bars are hidden while mirroring; swipe in from the top or bottom edge to bring them back for a moment. Its own Back and volume buttons keep acting on your phone. Leaving the app also ends the session.

To hear the other phone as well, touch and hold a saved phone and choose **Play its sound on this phone**. The other phone then needs Android 11 or newer and stays silent itself while it is mirrored; this is how the scrcpy server captures sound. Sound that falls more than about 150 ms behind is skipped forward so it stays with the picture.

## Your phones

<p align="center">
  <img src="docs/screenshots/devices.png" width="360" alt="Droid2Droid's list in dark mode: one saved phone marked Ready with a gold dot">
  &nbsp;
  <img src="docs/screenshots/devices-light.png" width="360" alt="The same list in light mode">
</p>

A paired phone stays under **Your phones**. A gold dot marks one that can be reached right now. Android gives Wireless debugging a new port every time it is switched on, so a saved phone is recognised by the name it advertises on the Wi‑Fi and is found again without pairing again. If it is not found, the screen says so and offers **Try again**.

The app follows your phone's light or dark setting. The mirror itself is always dark, so the picture is never framed in white.

## Setup

Do this once for each phone you want to mirror:

1. On that phone, enable Developer options (tap **Build number** seven times under About phone), then open Developer options → **Wireless debugging** and switch it on.
2. There, tap **Pair device with pairing code** and leave the dialog open.
3. Open Droid2Droid on your phone. The other phone appears under **Found on this Wi‑Fi** as "Showing a pairing code". Tap it and type the six digits.

The phone is then saved and the mirror opens.

- **Pair by address** is for a phone that does not show up by itself. Copy the address, both ports and the code from its Wireless debugging screen.
- **Connect by address** is for a phone already listening on a fixed port, such as after `adb tcpip 5555` from a computer. The other phone asks to allow debugging from your phone the first time.

## Build

```sh
git clone https://github.com/Salazar-Prime/droid2droid.git
cd droid2droid
bash build.sh
adb -s <serial> install -r droid2droid.apk
```

The build uses the Android SDK tools directly; there is no Gradle project. It needs a JDK, `curl`, `zip`, and an Android SDK with build-tools 36.0.0 and the `android-34` platform. Point `ANDROID_HOME` at the SDK (the default is Homebrew's `/opt/homebrew/share/android-commandlinetools`) and, for other build-tools, set `ANDROID_BUILD_TOOLS_VERSION`.

The first build downloads Bouncy Castle 1.83 (used for the pairing handshake) and the scrcpy 3.3.4 server from their official releases into the ignored `.deps/` folder and checks each file's SHA‑256. The server is bundled in the APK; its version must match `ScrcpySession.SERVER_VERSION`.

Without further settings the APK is signed with a debug key that the build creates as `debug.keystore` on first use. Android only updates an installed app from the same key, so keep that file, or sign with your own key:

```sh
DROID2DROID_KEYSTORE=/path/to/release.keystore \
DROID2DROID_KEY_ALIAS=myalias \
DROID2DROID_KEYSTORE_PASSWORD=... \
bash build.sh
```

## Privacy

- Pairing gives your phone the same access to the other phone that a paired computer has: full ADB, which includes running shell commands and installing apps. Only pair phones you own or are allowed to control.
- Droid2Droid uses that access to copy the scrcpy server to `/data/local/tmp` on the other phone, start it and talk to it.
- The picture, sound and touches travel directly between the two phones over your Wi‑Fi. The app holds only the Internet and network-state permissions, connects only to the phones you add, and sends no analytics or telemetry.
- Your phone's ADB key is created on first launch and kept in the app's private storage. The app is excluded from Android backups.
- To take the access away, open Wireless debugging on the other phone and remove `droid2droid@<your phone's model>` from **Paired devices**. **Forget this phone** in Droid2Droid only removes it from the list on your phone.
- Wireless debugging left switched on is reachable by anything on that Wi‑Fi that holds a paired key. Switch it off when it is not needed.

## Feature checklist

- [x] Mirror another Android phone full-screen and control it by touch
- [x] Pair with a six‑digit code, with no computer, no cable and no app on the other phone
- [x] Find a paired phone again on the Wi‑Fi without pairing again
- [x] Reach Power, volume, Rotate and screen-off from a floating button you can move
- [x] Play the other phone's sound on your phone
- [x] Connect by address to a phone on a fixed ADB port
- [x] Light and dark themes that follow your phone

## Limits

- The automated end-to-end check runs on Android 14 emulators, where pairing with a code was also checked by hand. Emulators accept every ADB key on a fixed port and have no sound, so the "not paired" and "Allow debugging?" paths are covered by the host tests alone, and sound was checked only as far as the stream being played, not by ear.
- Pairing with a code cannot be done on one phone alone: Android closes the pairing dialog when its Settings screen goes to the background.
- The picture is H.264 at up to 60 frames a second, no larger than your phone's screen. Screens that Android marks as secure (some banking and video apps) show black.
- No clipboard sharing or file transfer.
- Networks that keep devices from reaching each other, such as many guest networks, will not work.

## Development

```sh
bash tests/test.sh
bash tests/emulator.sh emulator-5586 emulator-5584
```

`tests/test.sh` runs the host tests with a plain JDK, no device needed: the ADB key format, the plain and TLS connection paths with their "allow debugging" and "not paired" outcomes against a mock device, scrcpy's control message layouts, reading the picture size from the video stream, and the pairing handshake with a right and a wrong code, including Google's own `adb pair` pairing with this implementation (when `adb` is installed).

`tests/emulator.sh` is an end-to-end check on two running emulators that share the emulator's virtual Wi‑Fi: the first runs the app and mirrors the second by address. It checks that a picture arrives, that a touch on the picture lands on the same spot of the mirrored emulator, that Rotate in the floating button's menu turns it, and that stopping ends the server there. It refuses anything that is not an emulator, installs only on the first one, and leaves one saved phone in the app there. It needs `python3`.

| Files in `src/io/github/salazarprime/droid2droid/` | What they do |
| --- | --- |
| `AdbKey`, `AdbConnection`, `AdbStream`, `AdbSync` | ADB over TCP and TLS: keys, authentication, streams, file push |
| `AdbPairing`, `Spake2` | Pairing with the six‑digit code |
| `ScrcpySession`, `ControlMessages`, `H264Sps` | Starting the scrcpy server and its video, sound and control streams |
| `Discovery`, `DeviceStore` | Finding phones on the Wi‑Fi and remembering paired ones |
| `MainActivity`, `MirrorActivity`, `FloatingButton`, `VideoDecoder`, `AudioPlayer`, `Ui` | The two screens, the floating button, decoding and playback |

The colours live in `res/values/colors.xml` (light) and `res/values-night/colors.xml` (dark). `docs/icon.svg` is the icon's master; `res/drawable/ic_launcher_*.xml` hold the same shapes as Android vectors.

The APK includes the scrcpy server (Apache License 2.0) and Bouncy Castle (MIT License). See [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md).
