# Phone Mirror

An Android app that shows another Android phone's screen on your phone and lets
you control it by touch, over Wi‑Fi.

It does on a phone what `adb` and [scrcpy](https://github.com/Genymobile/scrcpy)
do on a computer, with no computer involved: the app speaks ADB over Wi‑Fi
itself, including pairing with a six‑digit code, and starts the scrcpy server on
the other phone. Nothing is installed on the other phone. This project is not
affiliated with scrcpy or Genymobile.

**Status:** early. It has been checked on Android 14 emulators only, not yet on
real phones. See [Limits](#limits).

Your phone needs Android 10 or newer. The other phone needs **Wireless
debugging** (Android 11 or newer), and both must be on the same Wi‑Fi.

## Set up the other phone (once)

1. On the phone you want to mirror, enable Developer options (tap **Build
   number** seven times under About phone), then open Developer options →
   **Wireless debugging** and switch it on.
2. There, tap **Pair device with pairing code** and leave the dialog open.
3. Open Phone Mirror on your phone. The other phone appears under **Found on
   this Wi‑Fi** as "Showing a pairing code". Tap it and type the six digits.

The phone is then saved under **Your phones** and the mirror opens. Pairing is
needed only once per phone.

If the other phone does not show up by itself, use **Pair by address** and copy
the address, both ports and the code from its Wireless debugging screen.

## Mirroring

Tap a saved phone. The picture fills the screen and touches on it go to the
other phone, so its own navigation and its on-screen keyboard work as they do on
the phone itself.

A small floating button holds what touch cannot reach: **Power button**,
**Volume up** and **Volume down**, **Rotate**, turning the other phone's screen
off while mirroring continues, and **Stop mirroring**. Drag the button to move
it; it rests against the nearer side and stays where you leave it. Rotate holds
while the other phone's auto-rotate is off; with it on, that phone turns back to
match how it is being held.

Your phone's status and navigation bars are hidden while mirroring; swipe in
from the top or bottom edge to bring them back for a moment. Its own Back and
volume buttons keep acting on your phone.

Leaving the app or tapping Stop mirroring ends the session, and the scrcpy
server on the other phone exits with it.

Android gives Wireless debugging a new port every time it is switched on. A
saved phone is recognised by the name it advertises on the Wi‑Fi, so it is found
again without pairing again. If the other phone is not found, the screen says so
and offers **Try again**.

### Sound

Touch and hold a saved phone and choose **Play its sound on this phone**. The
other phone then needs Android 11 or newer and stays silent itself while it is
mirrored; this is how the scrcpy server captures sound. Sound that falls more
than about 150 ms behind is skipped forward so it stays with the picture.

### A phone on a fixed ADB port

**Connect by address** is for a phone already listening on a fixed port, such as
after `adb tcpip 5555` from a computer. The other phone asks to allow debugging
from your phone the first time.

## What pairing allows

Pairing gives your phone the same access to the other phone that a paired
computer has: full ADB, which includes running shell commands and installing
apps. Phone Mirror uses it to copy the scrcpy server to `/data/local/tmp`, start
it and talk to it. Only pair phones you own or are allowed to control.

- Your phone's ADB key is created on first launch and kept in the app's private
  storage. The app is excluded from Android backups.
- The app holds only the Internet and network-state permissions and connects
  only to the phones you add.
- To take the access away, open Wireless debugging on the other phone and
  remove `phone-mirror@<your phone's model>` from **Paired devices**. **Forget
  this phone** in Phone Mirror only removes it from the list on your phone.
- Wireless debugging left switched on is reachable by anything on that Wi‑Fi
  that holds a paired key. Switch it off when it is not needed.

## Build

The build uses the Android SDK tools directly; there is no Gradle project. It
needs a JDK, `curl`, `zip`, and an Android SDK with build-tools 36.0.0 and the
`android-34` platform. Point `ANDROID_HOME` at the SDK (the default is
Homebrew's `/opt/homebrew/share/android-commandlinetools`) and, for other
build-tools, set `ANDROID_BUILD_TOOLS_VERSION`.

```sh
bash build.sh
```

This writes `phone-mirror.apk`. The first build downloads Bouncy Castle 1.83
(used for the pairing handshake) and the scrcpy 3.3.4 server from their official
releases into the ignored `.deps/` folder and checks each file's SHA‑256. The
server is bundled in the APK; its version must match
`ScrcpySession.SERVER_VERSION`.

### Signing

Without further settings the APK is signed with a debug key that the build
creates as `debug.keystore` on first use. Android only updates an installed app
from the same key, so keep that file, or sign with your own key:

```sh
PHONE_MIRROR_KEYSTORE=/path/to/release.keystore \
PHONE_MIRROR_KEY_ALIAS=myalias \
PHONE_MIRROR_KEYSTORE_PASSWORD=... \
bash build.sh
```

### Install

```sh
adb -s <serial> install -r phone-mirror.apk
```

## Tests

```sh
bash tests/test.sh
```

Host tests with a plain JDK, no device needed: the ADB key format, the plain and
TLS connection paths with their "allow debugging" and "not paired" outcomes
against a mock device, scrcpy's control message layouts, reading the picture
size from the video stream, and the pairing handshake with a right and a wrong
code, including Google's own `adb pair` pairing with this implementation (when
`adb` is installed).

```sh
bash tests/emulator.sh emulator-5586 emulator-5584
```

End-to-end check on two running emulators that share the emulator's virtual
Wi‑Fi: the first runs the app and mirrors the second by address. It checks that
a picture arrives, that a touch on the picture lands on the same spot of the
mirrored emulator, that Rotate in the floating button's menu turns it, and that
stopping ends the server there. It refuses anything that is not an emulator,
installs only on the first one, and leaves one saved phone in the app there. It
needs `python3`.

## Where things are

| Files in `src/io/github/salazarprime/phonemirror/` | What they do |
| --- | --- |
| `AdbKey`, `AdbConnection`, `AdbStream`, `AdbSync` | ADB over TCP and TLS: keys, authentication, streams, file push |
| `AdbPairing`, `Spake2` | Pairing with the six‑digit code |
| `ScrcpySession`, `ControlMessages`, `H264Sps` | Starting the scrcpy server and its video, sound and control streams |
| `Discovery`, `DeviceStore` | Finding phones on the Wi‑Fi and remembering paired ones |
| `MainActivity`, `MirrorActivity`, `VideoDecoder`, `AudioPlayer`, `Ui` | The two screens, decoding and playback |

## Limits

- Checked on Android 14 emulators only so far. Emulators accept every ADB key
  and have no sound, so the "not paired" and "Allow debugging?" paths are covered
  by the host tests alone, and sound was checked only as far as the stream being
  played, not by ear.
- Pairing with a code cannot be done on one phone alone: Android closes the
  pairing dialog when its Settings screen goes to the background.
- The picture is H.264 at up to 60 frames a second, no larger than your phone's
  screen. Screens that Android marks as secure (some banking and video apps)
  show black.
- No clipboard sharing or file transfer.
- Networks that keep devices from reaching each other, such as many guest
  networks, will not work.

## Third-party software

The APK includes the scrcpy server (Apache License 2.0) and Bouncy Castle (MIT
License). See [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md).
