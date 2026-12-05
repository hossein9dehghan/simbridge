# Contributing to SimBridge

Thank you for helping. Issues, phone reports, translations and pull requests are all welcome.

## Reporting a problem

Open an [issue](https://github.com/hossein9dehghan/simbridge/issues/new/choose) and pick a form. The most useful reports say:

- the phone with the SIM (maker, model, Android version) and the other device (iPhone model and iOS version, or Android phone);
- the SimBridge build (Settings › About on Android, Settings on the iPhone);
- what you did, what you expected, and what happened.

The Android app has **Send a problem report** (in About or Check-up): it makes a report without phone numbers, names, message text or keys.
Attach it. **Never post** phone numbers, message text, pairing codes or screenshots that show them.

## A new phone model

Call sound and keeping the SIM phone silent depend on the maker and model. If you try SimBridge on a phone that is not
listed in the README, open an issue with the **Phone report** form, even when everything works.

## Building

See [Building and installing](README.md#building-and-installing) in the README. Before a pull request run the tests:

```bash
cd protocol/kotlin && ./gradlew test
```

```bash
cd android && ./gradlew --max-workers=2 :app:testDebugUnitTest :link:testDebugUnitTest :remote:testDebugUnitTest :app:lintDebug
```

```bash
cd ios && xcodegen generate && xcodebuild test -project SimBridge.xcodeproj -scheme SimBridge -destination 'platform=iOS Simulator,name=iPhone 17e'
```

## Rules of the project

- **Licence:** your contribution is under the MIT License of this project. No GPL, LGPL or AGPL code or libraries.
  When you follow another project's source, name it in [`android/NOTICE`](android/NOTICE).
- **Privacy:** nothing may log or send message text, phone numbers, names, codes or keys. No servers, accounts, analytics or ads.
- **Protocol:** a change to what the phones send is a change to [`protocol/`](protocol): update the document, the `.proto`,
  both implementations and the test vectors together. Old builds on the other phone must keep working, or fail clearly.
- **Safety:** emergency numbers are never placed through the second device.
- **Languages:** every text exists in English and Persian (`values`/`values-fa` on Android, the `.xcstrings` catalogs on iOS).
- **Style:** follow the code around your change; Kotlin and Swift with strict concurrency, small focused commits.

## Pull requests

1. Fork, make a branch, keep the change to one subject.
2. Run the tests above; add tests for what you change.
3. Describe what changed, why, and on which phones you tried it.
