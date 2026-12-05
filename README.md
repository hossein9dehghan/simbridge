<p align="center"><img src="docs/screenshots/icon.png" width="120" alt="SimBridge icon"></p>

<h1 align="center">SimBridge</h1>

**Use the SIM card of one Android phone from another phone: an iPhone, or a second Android phone.**

> **Android to Android works too. You do not need an iPhone.** Put the SIM in one Android phone, and use its number from any
> other Android phone (Android 8 or later), or from an iPhone or iPad.

SimBridge turns an Android phone with a SIM card into a second line for another device. Texts to that SIM appear on your
other phone, and you answer them there. Calls to that number ring on your other phone, and you can talk through it. The two phones talk
**directly to each other over Bluetooth and local Wi‑Fi**. There is no server, no account and no cloud.

**[Download](https://github.com/hossein9dehghan/simbridge/releases/latest)** · [Install page](https://hossein9dehghan.github.io/simbridge/) · [فارسی](README.fa.md) · [License](LICENSE) · [Third-party notices](android/NOTICE) · [Protocol](protocol/) · [Feedback](#feedback) · [Support ♥](#support-the-project)

**iPhone**

<p align="center">
<img src="docs/screenshots/iphone/messages.jpg" width="15%" alt="messages">
<img src="docs/screenshots/iphone/conversation.jpg" width="15%" alt="conversation">
<img src="docs/screenshots/iphone/inCall.jpg" width="15%" alt="inCall">
<img src="docs/screenshots/iphone/dialer.jpg" width="15%" alt="dialer">
<img src="docs/screenshots/iphone/contacts.jpg" width="15%" alt="contacts">
<img src="docs/screenshots/iphone/connection.jpg" width="15%" alt="connection">
</p>

<p align="center">
<img src="docs/screenshots/iphone/messages-dark.jpg" width="15%" alt="messages (dark)">
<img src="docs/screenshots/iphone/conversation-dark.jpg" width="15%" alt="conversation (dark)">
<img src="docs/screenshots/iphone/inCall-dark.jpg" width="15%" alt="inCall (dark)">
<img src="docs/screenshots/iphone/dialer-dark.jpg" width="15%" alt="dialer (dark)">
<img src="docs/screenshots/iphone/contacts-dark.jpg" width="15%" alt="contacts (dark)">
<img src="docs/screenshots/iphone/connection-dark.jpg" width="15%" alt="connection (dark)">
</p>

**Android** (the phone with the SIM, and a second Android phone)

<p align="center">
<img src="docs/screenshots/android/home-ready.jpg" width="15%" alt="SIM phone: ready">
<img src="docs/screenshots/android/pair.jpg" width="15%" alt="Pairing code">
<img src="docs/screenshots/android/controls.jpg" width="15%" alt="Controls">
<img src="docs/screenshots/android/second-messages.jpg" width="15%" alt="Second phone: texts">
<img src="docs/screenshots/android/second-conversation.jpg" width="15%" alt="Second phone: conversation">
<img src="docs/screenshots/android/second-call.jpg" width="15%" alt="Second phone: call">
</p>

<p align="center">
<img src="docs/screenshots/android/home-ready-dark.jpg" width="15%" alt="SIM phone: ready (dark)">
<img src="docs/screenshots/android/pair-dark.jpg" width="15%" alt="Pairing code (dark)">
<img src="docs/screenshots/android/controls-dark.jpg" width="15%" alt="Controls (dark)">
<img src="docs/screenshots/android/second-messages-dark.jpg" width="15%" alt="Second phone: texts (dark)">
<img src="docs/screenshots/android/second-conversation-dark.jpg" width="15%" alt="Second phone: conversation (dark)">
<img src="docs/screenshots/android/second-call-dark.jpg" width="15%" alt="Second phone: call (dark)">
</p>

> **Status: early, for people who can build apps themselves.** It is tested on one Samsung phone (Android 16) with an iPhone,
> and partly on a Galaxy A70 (Android 11). Other phones may behave differently, especially for call sound. There is no App Store
> or Play Store release: the files are on the [Releases page](https://github.com/hossein9dehghan/simbridge/releases/latest).
> **Do not rely on it for emergency calls.**

---

## Contents

- [What it does](#what-it-does)
- [How it works](#how-it-works)
- [Requirements](#requirements)
- [Install from Releases](#install-from-releases)
- [Repository layout](#repository-layout)
- [Building and installing](#building-and-installing)
  - [Android app](#1-android-app-the-sim-phone-and-the-second-android-phone)
  - [iPhone app](#2-iphone-app)
  - [Renewing the iPhone app every 7 days (free Apple ID)](#3-renewing-the-iphone-app-every-7-days-free-apple-id)
  - [Packages for friends (IPA, APK, SideStore)](#4-packages-for-friends-ipa-apk-sidestore)
- [First setup on the phones](#first-setup-on-the-phones)
- [Call sound (Android 11 and newer)](#call-sound-android-11-and-newer)
- [Security and privacy](#security-and-privacy)
- [Tests](#tests)
- [Known limits](#known-limits)
- [Feedback](#feedback)
- [Support the project](#support-the-project)
- [Contributing](#contributing)
- [License](#license)

---

## What it does

**On the iPhone (or iPad), for the Android phone's SIM**

- **Texts:** read, answer, start new conversations; MMS pictures and files; scheduled texts; replies from the notification;
  search; read state and deleting kept the same on both phones (optional switch on the Android phone).
- **Calls:** incoming calls ring with the native iOS call screen (CallKit), also on a locked iPhone. Answer, decline, end,
  place calls, keypad tones, hold and call waiting, switch between two calls, and an audio menu (iPhone, speaker, headset, car).
- **Call sound:** two-way sound of the call on the iPhone (Opus codec). The Android phone's own earpiece and microphone are
  silenced during the call where the phone allows it.
- **Contacts and call list:** the Android phone's contacts and call history, missed calls, edit contacts and favourites.
- **Two SIM cards:** choose the SIM for each text or call.
- **Android phone controls:** battery, signal, airplane mode, mobile data, network mode (4G/5G), silent mode, flashlight,
  ring the phone to find it, and USSD codes.
- **Internet sharing:** use the Android phone's hotspot or Bluetooth tethering from the iPhone, and share its VPN.
- **Mirrored notifications** from the Android phone (optional).
- **Files and photos** in both directions, also through the iOS share sheet.
- **Widgets and Live Activity** with line status, a **"left behind" alert** when the phones lose each other, an
  **encrypted backup**, Shortcuts and Focus filters.
- English and Persian (right to left).

**A second Android phone instead of an iPhone**

The same Android app has two roles. On the first start you choose **"This phone has the SIM"** or **"This is the second phone"**.
The second phone gets texts, calls with sound, contacts and the controls, like the iPhone. Several devices may use one SIM
phone at the same time; a call can be moved from one to another.

## How it works

```
 ┌──────────────────────────┐   Bluetooth LE (GATT, L2CAP)    ┌──────────────────────────┐
 │  Android phone with SIM  │ ◄─────────────────────────────► │  iPhone / iPad           │
 │  app role "SIM phone"    │   local Wi‑Fi (TCP, Bonjour)    │  or a second Android     │
 │                          │   end-to-end encrypted          │                          │
 │  SMS/MMS provider        │                                 │  CallKit, notifications, │
 │  Telecom (calls)         │                                 │  SwiftUI app             │
 │  helper (call sound)     │                                 │                          │
 └──────────────────────────┘                                 └──────────────────────────┘
```

- **Pairing:** the SIM phone shows a QR code (valid once, for five minutes). The other device scans it. After that the
  devices find each other by themselves.
- **Encryption:** P‑256 keys, ECDH with HKDF‑SHA256 for each session, AES‑256‑GCM for every message. The iPhone's key lives in
  the Secure Enclave, the Android key in the Android Keystore. See [`protocol/crypto.md`](protocol/crypto.md); test vectors in
  [`protocol/test-vectors`](protocol/test-vectors) check that Kotlin and Swift produce the same bytes.
- **Messages:** Protocol Buffers ([`protocol/simbridge.proto`](protocol/simbridge.proto)), one schema for Kotlin and Swift.
- **Transports:** Bluetooth LE GATT for small messages (works while the iPhone sleeps), L2CAP and TCP streams for sound and
  files. See [`protocol/transport.md`](protocol/transport.md).
- **Call sound:** Android lets no ordinary app hear or speak into a phone call. SimBridge starts a small **helper process with
  the rights of Android's shell user**, the same rights the developer tools have. It is started once through
  **Wireless debugging** on the phone itself: no root and no computer. The app pairs with Android's own debugging service
  using the pairing code. The helper records the call's downlink, plays the iPhone's voice into the uplink, and keeps the
  phone's earpiece silent. See [`protocol/audio.md`](protocol/audio.md).

## Requirements

| | Minimum | Notes |
|---|---|---|
| SIM phone | Android 8.0 (API 26) | Texts and ringing. **Call sound needs Android 11 or newer**, Wi‑Fi and Developer options. |
| iPhone / iPad | iOS 26 | iPhone and iPad. |
| Second Android phone | Android 8.0 | On Android 8 and 9 call sound only over Wi‑Fi. |
| To build the iPhone app | a Mac with **Xcode 27.2** (Swift 6), [XcodeGen](https://github.com/yonaskolb/XcodeGen) | A free Apple ID is enough (the app then runs 7 days per signature). |
| To build the Android app | **JDK 17**, Android SDK 35, NDK 28.2.13676358, CMake 3.31.6 | Android Studio installs all of them. |

## Install from Releases

No need to build anything: every version is on the **[Releases page](https://github.com/hossein9dehghan/simbridge/releases/latest)**, and the
**[install page](https://hossein9dehghan.github.io/simbridge/)** has one button for each phone. Open it on the phone itself.

| File | For |
|---|---|
| `SimBridge-android-<build>.apk` | The Android phone with the SIM, and a second Android phone. |
| `SimBridge-<version>-<build>.ipa` | iPhone and iPad, through SideStore, AltStore or Sideloadly. |
| `SHA256SUMS.txt` | Check the files: `shasum -a 256 -c SHA256SUMS.txt` |

The APK is signed with the SimBridge release key. Its certificate's SHA-256 fingerprint is
`A1:90:82:A8:C7:71:CA:AE:97:26:0D:72:71:9B:1B:2B:34:85:CC:5A:E7:5B:59:8A:7F:69:5B:5F:93:DC:71:46` (check with `apksigner verify --print-certs`). Every later version is signed with the same key, so it installs over
the one before. If you have a build of your own or an earlier test build, uninstall it first.

**Android phone with the SIM**

1. Download the `.apk` on that phone and open it. Allow installing from this source. Play Protect may warn about an app it
   does not know: choose **More details › Install anyway**.
2. Open SimBridge and choose **This phone has the SIM**, then follow the steps (see [First setup](#first-setup-on-the-phones)).

**iPhone or iPad**

1. Set up [SideStore](https://sidestore.io) once ([guide](https://hossein9dehghan.github.io/simbridge/sidestore.html); a computer and a cable are needed
   once, about 15 minutes). It signs apps with your own Apple ID on the iPhone, and renews them every 7 days by itself.
2. In SideStore or AltStore add this source and install SimBridge from it:
   ```
   https://hossein9dehghan.github.io/simbridge/source.json
   ```
   Or install the `.ipa` with Sideloadly from a computer (next section).
3. Turn on **Settings › Privacy & Security › Developer Mode**, open SimBridge and scan the code on the Android phone.

A separate Apple ID for this is the safer choice; never give its password to anybody.

<details>
<summary><b>Installing on the iPhone with Sideloadly (Windows or Mac), step by step</b></summary>

[Sideloadly](https://sideloadly.io) installs an `.ipa` from a computer and signs it with your Apple ID. About 10 minutes the first time.

1. **On the computer:** download Sideloadly from [sideloadly.io](https://sideloadly.io) and install it.
   On Windows also install **iTunes** and **iCloud** from Apple's website (not the Microsoft Store versions); Sideloadly
   needs their drivers.
2. Download `SimBridge-<version>-<build>.ipa` from the [Releases page](https://github.com/hossein9dehghan/simbridge/releases/latest).
3. Connect the iPhone with a cable, unlock it, and tap **Trust** on the iPhone when it asks about this computer.
4. Open Sideloadly. Your iPhone appears under **iDevice**. Drag the `.ipa` onto the IPA icon.
5. Type your **Apple ID** (email) and press **Start**. Sideloadly asks for its password and, if two-factor authentication is on,
   for the code that appears on your Apple devices. The password goes to Apple only. A separate free Apple ID is the safer choice.
   Leave the **Advanced options** as they are: do not remove app extensions (the widgets and the share sheet need them).
6. Wait for **Done**. On the iPhone open **Settings › General › VPN & Device Management**, tap your Apple ID and **Trust**.
7. Turn on **Settings › Privacy & Security › Developer Mode**. The iPhone restarts; confirm **Turn On** after the restart.
8. Open SimBridge, and scan the code that the Android phone shows.

**Every 7 days** a free Apple ID's signature runs out and SimBridge does not open until it is installed again. Do steps 3–5
again with the same `.ipa` (or a newer one): the app's data and pairing stay. Sideloadly can also do it by itself: tick
**Automatic Refresh** in Sideloadly, keep the computer on with Sideloadly running, and the iPhone on the same Wi‑Fi (Wi‑Fi sync
must be on: in Finder on a Mac, or iTunes on Windows, select the iPhone and tick "Show this iPhone when on Wi‑Fi").

Good to know: a free Apple ID may have 3 sideloaded apps at a time and create 10 app identifiers a week; SimBridge uses
3 identifiers (the app, its widgets and its share sheet).

</details>

**Second Android phone:** install the same `.apk`, choose **This is the second phone**, and scan the code of the SIM phone.

## Repository layout

| Folder | What is in it |
|---|---|
| [`android/`](android) | Android Studio project (Kotlin, Jetpack Compose). Modules: `app` (the app, the shell helper, Wireless debugging pairing), `link` (the SIM phone's side: link, calls, texts, sound, Opus in C), `remote` (the second-phone role). |
| [`ios/`](ios) | iPhone and iPad app (SwiftUI). `project.yml` is the XcodeGen spec; the `.xcodeproj` is generated. Targets: `SimBridge`, `SimBridgeWidgets`, `SimBridgeShare`. |
| [`protocol/`](protocol) | The wire protocol: `simbridge.proto`, a document for each part (crypto, transport, audio, calls, rows, sync, sharing, …), Kotlin and Swift packages, test vectors. |
| [`scripts/`](scripts) | Mac scripts: `package.sh` (IPA, APK, SideStore source, install page), `renew-iphone.sh` (keeps the iPhone app signed), `phase0.sh` (sound tests). |
| [`site/`](site) | The install page, published to GitHub Pages by `.github/workflows/pages.yml`. |
| [`docs/`](docs) | Screenshots, design system, what each Android version allows, and the encrypted backup format. Some of it is in Persian. |

## Building and installing

Clone the repository first:

```bash
git clone https://github.com/hossein9dehghan/simbridge.git && cd simbridge
```

### 1. Android app (the SIM phone, and the second Android phone)

Open the `android` folder in Android Studio and run the `app` configuration, or from a terminal:

```bash
cd android && ./gradlew :app:assembleDebug
```

The APK is `android/app/build/outputs/apk/debug/app-debug.apk`. Install it with Android Studio, or with `adb install -r` over
USB, or copy the file to the phone and open it (allow "Install unknown apps" for your file manager). Install the same APK on the
SIM phone and, if you use one, on the second Android phone.

The debug build is signed with Android Studio's debug key. For a release APK signed with your own key, see
`ANDROID=release` in [section 4](#4-packages-for-friends-ipa-apk-sidestore).

### 2. iPhone app

```bash
brew install xcodegen
cd ios && xcodegen generate && open SimBridge.xcodeproj
```

1. In Xcode › Settings › Accounts, sign in with your Apple ID.
2. Select each of the three targets (`SimBridge`, `SimBridgeWidgets`, `SimBridgeShare`) › **Signing & Capabilities** ›
   tick **Automatically manage signing** and choose your team. Check that **App Groups** shows `group.dev.simbridge.ios`
   ticked in all three.
3. **Bundle identifiers must be unique on Apple's side.** If Xcode says `dev.simbridge.ios` is not available, use your own
   prefix everywhere in the iOS project (for example `com.yourname.simbridge`):

   ```bash
   cd ios && grep -rlE "dev\.simbridge\.ios" project.yml SimBridge SimBridgeShare SimBridgeWidgets | xargs sed -i '' 's/dev\.simbridge\.ios/com.yourname.simbridge/g' && xcodegen generate
   ```

4. Connect the iPhone by cable, choose it as the destination, and press **Run**. On the iPhone, allow the developer in
   Settings › General › VPN & Device Management, and switch on **Developer Mode** (Settings › Privacy & Security) when iOS asks.

With a free Apple ID, iOS stops the app after **7 days** until it is installed again. The next section does that by itself.

### 3. Renewing the iPhone app every 7 days (free Apple ID)

[`scripts/renew-iphone.sh`](scripts/renew-iphone.sh) builds the committed iPhone source and installs it again, over Wi‑Fi or
cable. The app's data stays. Find your iPhone's identifier and install the job once:

```bash
xcrun devicectl list devices
```

```bash
SIMBRIDGE_IPHONE=<identifier> scripts/renew-iphone.sh --install
```

It copies the source out of your working folder (macOS does not let background jobs read Desktop or Documents) and adds a
`launchd` job that looks every 4 hours and renews when the last renewal is 3 days old. The iPhone must be paired with the Mac
once by cable and on the same Wi‑Fi later. The log is in `~/Library/Logs/SimBridge/renew.log`.

- `scripts/renew-iphone.sh --update`: copy the current source again and renew now (after you pulled a new version).
- `scripts/renew-iphone.sh --uninstall`: remove the job.

### 4. Packages for friends (IPA, APK, SideStore)

```bash
scripts/package.sh <build-number> [https://where.the.files.will.be]
```

With `ANDROID=release` and `SIMBRIDGE_KEYSTORE`, `SIMBRIDGE_KEYSTORE_PASS`, `SIMBRIDGE_KEY_ALIAS` set, the APK is a release build
signed with your key; otherwise it is the debug build.

This makes, in `dist/<build-number>/`: an IPA with no signature of yours (each person signs it with their own Apple ID, for
example in [SideStore](https://sidestore.io) or AltStore), the APK, SHA-256 checksums, a SideStore/AltStore source and an
install page. Nothing is uploaded.

## First setup on the phones

1. **SIM phone:** open SimBridge and choose **"This phone has the SIM"**. Grant the permissions it asks for, one by one, each
   with its reason: Nearby devices, SMS, Phone, Call log, Contacts (optional), Notifications. Each can be refused; only that
   part stays off.
2. **Turn it on**, and allow it to run in the background. On Samsung phones also add it to Settings › Battery ›
   Background usage limits › **Never sleeping apps**.
3. **Pair:** switch Bluetooth on. On the iPhone open SimBridge and scan the code that the Android phone shows. The code works
   once and for five minutes; do not show it to anyone.
4. Optional, on the SIM phone: **call sound** (next section), and the switch that lets the iPhone mark texts as read and
   delete them on the Android phone.


## Call sound (Android 11 and newer)

One time, about ten minutes, on the SIM phone. The app's page **"Set up call audio"** shows the same steps with pictures.

1. Join a Wi‑Fi network you trust (no internet needed).
2. Allow notifications for SimBridge: the pairing code is typed into its notification.
3. Show **Developer options**: Settings › About phone (› Software information on Samsung) › tap **Build number** seven times.
4. In Developer options switch on **Wireless debugging**, and tick **Always allow on this network**.
5. In SimBridge tap **I am ready for the code**. Then in Wireless debugging tap **Pair device with pairing code**, leave the
   dialog open, and type the six digits into SimBridge's notification.
6. SimBridge starts its helper and says **"Call audio is ready"**. It restarts the helper by itself after a reboot, as long as
   Wireless debugging is allowed on that network.

While Wireless debugging is on, computers you paired with this phone can connect to it in the same network. To undo
everything: turn call audio off in the app, remove SimBridge under Wireless debugging › Paired devices, and turn Developer
options off.

How well the phone's own earpiece is silenced during a call depends on the model. It works on the phone it was tested on; on a
Galaxy A70 (Android 11) the sound reaches the iPhone in both directions, but the A70's earpiece is not silenced yet.

## Security and privacy

- **No servers, no accounts, no analytics, no ads.** Data goes from one of your devices to the other and stays there.
- Every message is encrypted end to end between the paired devices; keys are kept in the Secure Enclave and the Android Keystore
  and never leave them in plain form. Unpairing on either side deletes the keys.
- The helper runs with the shell user's rights only, which are less than root. It accepts commands only from the SimBridge
  app, which proves itself with a secret token.
- Logs never contain message text, phone numbers, names, codes or keys.
- Emergency numbers are refused on the second device: call them on a phone itself.
- Call recordings are never made or stored by the app (developer sound tests write to `docs/device-results`, which git ignores).

Please report security problems privately, through [Report a vulnerability](https://github.com/hossein9dehghan/simbridge/security/advisories/new)
(see [SECURITY.md](SECURITY.md)), not in a public issue.

## Tests

```bash
cd protocol/kotlin && ./gradlew test
```

```bash
cd android && ./gradlew --max-workers=2 :app:testDebugUnitTest :link:testDebugUnitTest :remote:testDebugUnitTest :app:lintDebug
```

```bash
cd ios && xcodegen generate && xcodebuild test -project SimBridge.xcodeproj -scheme SimBridge -destination 'platform=iOS Simulator,name=iPhone 17e'
```

Screen tests with screenshots: `./gradlew :app:testDebugUnitTest -Pscreenshots --tests '*screenshots*'` (Android) and
`ios/scripts/screenshots.sh` (iOS).

## Known limits

- Tested on few phones. Call sound and silencing the earpiece depend on the maker and model.
- On Android 8–10 there is no call sound on the SIM phone (Android allows the helper from 11 on).
- iOS does not wake an app that you swiped away in the app switcher: keep SimBridge in the background.
- The iPhone app is not on the App Store; with a free Apple ID it must be signed again every 7 days (see above).
- Samsung Messages keeps its own copy of the messages; SimBridge changes each message by its own address so that it notices.
- The app uses non-SDK Android interfaces in the helper; a future Android version may change them.

## Feedback

SimBridge gets better with every phone it is tried on. Please tell us how it works for you, good or bad:

- **[Something does not work](https://github.com/hossein9dehghan/simbridge/issues/new?template=bug.yml)**: a short form; the Android app's *About › Send a problem report*
  makes a report without numbers, names or message text.
- **[How it works on your phone](https://github.com/hossein9dehghan/simbridge/issues/new?template=phone.yml)**: even when everything works. This helps most, because
  call sound depends on the phone model.
- **[An idea](https://github.com/hossein9dehghan/simbridge/issues/new?template=idea.yml)**: something it could do, or do better.
- **[Questions and talk](https://github.com/hossein9dehghan/simbridge/discussions)**: anything else, in English or Persian.

Never post phone numbers, message text or pairing codes.

## Support the project

SimBridge is free, has no ads and collects nothing. If it is useful to you, a donation helps to keep working on it and to
test it on more phones. Thank you!

<table>
<tr>
<td align="center"><img src="docs/support/usdt-tron.png" width="200" alt="QR code: USDT on TRON"><br><b>USDT · TRON (TRC20)</b><br>lowest fees</td>
<td align="center"><img src="docs/support/usdt-evm.png" width="200" alt="QR code: USDT on BNB Smart Chain or Ethereum"><br><b>USDT · BNB Smart Chain (BEP20)<br>or Ethereum (ERC20)</b></td>
<td align="center"><img src="docs/support/btc.png" width="200" alt="QR code: Bitcoin"><br><b>Bitcoin (BTC)</b></td>
</tr>
</table>

**USDT on TRON (TRC20)**
```
TYvbbqtZGjSu3Exi5gFE43cq2U95RNmJWr
```
**USDT on BNB Smart Chain (BEP20) or Ethereum (ERC20)**: the same address for both
```
0x00b7b05E0A559C3E047fD32BB98578f61FD2b9bB
```
**Bitcoin (BTC)**
```
bc1qcmxexuvtp3jj0t9sxe2ry7gc6sfdndfkkkfhq0
```

> **Send only on the network named next to the address.** A coin sent on another network (for example USDT on TRON to the
> BNB/Ethereum address) is lost and cannot be returned. Copy the address, do not type it, and check its first and last
> characters before you send.

Starring the repository, reporting how it works on your phone, and telling friends help too.

## Contributing

Issues and pull requests are welcome: see [CONTRIBUTING.md](CONTRIBUTING.md), and [SECURITY.md](SECURITY.md) for security
problems. Before a pull request, run the tests above. Keep these rules of the project:

- No GPL, LGPL or AGPL code (the project is MIT and must stay compatible with app stores).
- Nothing logs message text, numbers, names, codes or keys.
- Write your own code; when you follow another project's source, add it to [`android/NOTICE`](android/NOTICE).
- When you test on a new phone, a device report (from the Android app's **About › Send a problem report**, which removes numbers and names) helps a lot.

## License

SimBridge is released under the [MIT License](LICENSE).

Third-party parts keep their own licences: libopus (BSD-3-Clause), Protocol Buffers (BSD-3-Clause), swift-protobuf
(Apache-2.0 with Runtime Library Exception), AndroidX, Kotlin and ZXing (Apache-2.0), code that follows BoringSSL, the Android
Open Source Project and scrcpy (Apache-2.0), and the Vazirmatn font (SIL Open Font License 1.1). The full list and texts are in
[`android/NOTICE`](android/NOTICE).

Android is a trademark of Google LLC. iPhone, iPad and iOS are trademarks of Apple Inc. SimBridge is not affiliated with
or endorsed by them.
