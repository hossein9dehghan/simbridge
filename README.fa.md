<p align="center"><img src="docs/screenshots/icon.png" width="120" alt="SimBridge icon"></p>

<div dir="rtl">

<h1 align="center">SimBridge</h1>

**سیم‌کارت یک گوشی اندرویدی را از روی گوشی دیگر استفاده کنید: آیفون، یا یک گوشی اندرویدی دیگر.**

> **اندروید به اندروید هم کار می‌کند؛ آیفون لازم نیست.** سیم‌کارت را در یک گوشی اندرویدی بگذارید و شماره‌اش را از هر گوشی
> اندرویدی دیگر (اندروید ۸ به بالا)، یا از آیفون و آیپد، استفاده کنید.

SimBridge گوشی اندرویدیِ سیم‌کارت‌دار را خط دوم یک دستگاه دیگر می‌کند. پیامک‌های آن سیم‌کارت روی گوشی دیگرتان می‌آیند و از
همان‌جا جواب می‌دهید. تماس‌های آن شماره روی گوشی دیگر زنگ می‌خورد و با همان صحبت می‌کنید. دو گوشی **مستقیم با هم، با بلوتوث و Wi‑Fi محلی**
حرف می‌زنند: بدون سرور، بدون حساب کاربری و بدون فضای ابری.

**[دانلود](https://github.com/hossein9dehghan/simbridge/releases/latest)** · [صفحه‌ی نصب](https://hossein9dehghan.github.io/simbridge/) · [English](README.md) · [مجوز](LICENSE) · [اطلاعیه‌های کد دیگران](android/NOTICE) · [پروتکل](protocol/) · [نظر و پیشنهاد](#نظر-و-پیشنهاد) · [حمایت ♥](#حمایت-از-پروژه)

**آیفون**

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

**اندروید** (گوشی سیم‌کارت‌دار و گوشی اندرویدی دوم)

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

> **وضعیت: نسخه‌ی اولیه، برای کسانی که خودشان می‌توانند برنامه بسازند.** روی یک گوشی سامسونگ (اندروید ۱۶) با آیفون امتحان شده و
> بخشی از آن روی Galaxy A70 (اندروید ۱۱). گوشی‌های دیگر ممکن است رفتار متفاوتی داشته باشند، مخصوصاً در صدای تماس. نسخه‌ای در
> App Store یا Play Store نیست؛ فایل‌ها در [صفحه‌ی Releases](https://github.com/hossein9dehghan/simbridge/releases/latest) هستند. **برای تماس اضطراری به آن تکیه نکنید.**

---

## چه کار می‌کند

**روی آیفون (یا آیپد)، برای سیم‌کارت گوشی اندروید**

- **پیامک:** خواندن، جواب دادن، گفتگوی تازه؛ عکس و فایل MMS؛ پیامک زمان‌بندی‌شده؛ جواب از داخل اعلان؛ جستجو؛ خوانده شدن و
  حذف، یکسان روی هر دو گوشی (با کلیدی که روی گوشی اندروید روشن می‌کنید).
- **تماس:** زنگ خوردن با صفحه‌ی تماس خود iOS (CallKit)، حتی روی صفحه‌ی قفل. جواب، رد، قطع، تماس گرفتن، صفحه‌کلید، نگه داشتن
  تماس و انتظار مکالمه، جابه‌جایی بین دو تماس، و منوی صدا (آیفون، بلندگو، هدست، خودرو).
- **صدای تماس:** صدای دوطرفه‌ی مکالمه روی آیفون (کدک Opus). گوشی و میکروفون خود اندروید در طول تماس ساکت می‌شوند، هر جا گوشی
  اجازه بدهد.
- **مخاطبین و تاریخچه‌ی تماس** گوشی اندروید، تماس‌های بی‌پاسخ، ویرایش مخاطب و علاقه‌مندی‌ها.
- **دو سیم‌کارت:** انتخاب سیم‌کارت برای هر پیامک یا تماس.
- **کنترل گوشی اندروید:** باتری، آنتن، حالت هواپیما، داده‌ی همراه، نوع شبکه (4G/5G)، بی‌صدا، چراغ‌قوه، زنگ زدن گوشی برای پیدا
  کردنش، و کدهای USSD.
- **اشتراک اینترنت:** استفاده از هات‌اسپات یا اشتراک بلوتوث گوشی اندروید روی آیفون، و اشتراک VPN آن.
- **اعلان‌های آینه‌شده** از گوشی اندروید (اختیاری).
- **فایل و عکس** در هر دو جهت، از منوی Share خود iOS هم.
- **ویجت و Live Activity** با وضعیت خط، **هشدار جا گذاشتن** وقتی دو گوشی از هم دور می‌شوند، **پشتیبان رمزشده**، Shortcuts و Focus.
- فارسی و انگلیسی (راست‌به‌چپ).

**گوشی اندرویدی دوم به‌جای آیفون**

همان برنامه‌ی اندروید دو نقش دارد. اولین بار انتخاب می‌کنید: **«این گوشی سیم‌کارت دارد»** یا **«این گوشی دوم است»**. گوشی دوم
مثل آیفون پیامک، تماس با صدا، مخاطبین و کنترل‌ها را دارد. چند دستگاه می‌توانند هم‌زمان از یک گوشی سیم‌کارت‌دار استفاده کنند
و تماس را می‌شود از یکی به دیگری برد.

## چطور کار می‌کند

- **جفت شدن:** گوشی سیم‌کارت‌دار یک کد QR نشان می‌دهد (فقط یک بار و پنج دقیقه معتبر). دستگاه دیگر آن را اسکن می‌کند. بعد از
  آن، دو دستگاه خودشان هم را پیدا می‌کنند.
- **رمزنگاری:** کلیدهای P‑256، برای هر نشست ECDH و HKDF‑SHA256، و هر پیام با AES‑256‑GCM. کلید آیفون در Secure Enclave
  و کلید اندروید در Android Keystore است. جزئیات: [`protocol/crypto.md`](protocol/crypto.md).
- **پیام‌ها:** Protocol Buffers ([`protocol/simbridge.proto`](protocol/simbridge.proto))، یک تعریف برای Kotlin و Swift.
- **ارتباط:** بلوتوث کم‌مصرف (GATT) برای پیام‌های کوچک، حتی وقتی آیفون خواب است؛ L2CAP و TCP برای صدا و فایل.
- **صدای تماس:** اندروید به هیچ برنامه‌ی معمولی اجازه نمی‌دهد صدای تماس را بشنود یا در آن حرف بزند. SimBridge یک **کمک‌برنامه
  با دسترسی کاربر shell اندروید** اجرا می‌کند، همان دسترسی ابزارهای برنامه‌نویسی. این کمک‌برنامه یک بار با **Wireless debugging**
  روی خود گوشی راه می‌افتد: بدون روت و بدون کامپیوتر. جزئیات: [`protocol/audio.md`](protocol/audio.md).

## پیش‌نیازها

| | حداقل | توضیح |
|---|---|---|
| گوشی سیم‌کارت‌دار | اندروید ۸ (API 26) | پیامک و زنگ. **صدای تماس اندروید ۱۱ یا بالاتر می‌خواهد**، به‌اضافه‌ی Wi‑Fi و Developer options. |
| آیفون / آیپد | iOS 26 | |
| گوشی اندرویدی دوم | اندروید ۸ | روی اندروید ۸ و ۹ صدای تماس فقط از Wi‑Fi. |
| ساختن برنامه‌ی آیفون | مک با **Xcode 27.2** و [XcodeGen](https://github.com/yonaskolb/XcodeGen) | Apple ID رایگان کافی است (هر امضا ۷ روز اعتبار دارد). |
| ساختن برنامه‌ی اندروید | **JDK 17**، Android SDK 35، NDK 28.2.13676358، CMake 3.31.6 | Android Studio همه را نصب می‌کند. |

## نصب از Releases

لازم نیست چیزی بسازید: هر نسخه در **[صفحه‌ی Releases](https://github.com/hossein9dehghan/simbridge/releases/latest)** است، و **[صفحه‌ی نصب](https://hossein9dehghan.github.io/simbridge/)** برای هر گوشی
یک دکمه دارد. آن را روی خود گوشی باز کنید.

| فایل | برای |
|---|---|
| `SimBridge-android-<build>.apk` | گوشی اندروید سیم‌کارت‌دار، و گوشی اندرویدی دوم |
| `SimBridge-<version>-<build>.ipa` | آیفون و آیپد، با SideStore، AltStore یا Sideloadly |
| `SHA256SUMS.txt` | بررسی درستی فایل‌ها: `shasum -a 256 -c SHA256SUMS.txt` |

فایل APK با کلید انتشار SimBridge امضا شده است. اثر انگشت SHA-256 گواهی آن
`A1:90:82:A8:C7:71:CA:AE:97:26:0D:72:71:9B:1B:2B:34:85:CC:5A:E7:5B:59:8A:7F:69:5B:5F:93:DC:71:46` است (بررسی با `apksigner verify --print-certs`). نسخه‌های بعدی هم با همین کلید امضا می‌شوند و روی نسخه‌ی قبلی
نصب می‌شوند. اگر نسخه‌ای را خودتان ساخته‌اید یا نسخه‌ی آزمایشی قبلی را دارید، اول آن را پاک کنید.

**گوشی اندروید سیم‌کارت‌دار**

1. فایل `.apk` را روی همان گوشی دانلود و باز کنید. نصب از این منبع را اجازه دهید. اگر Play Protect هشدار داد،
   **More details › Install anyway** را بزنید.
2. SimBridge را باز کنید، **این گوشی سیم‌کارت دارد** را بزنید و قدم‌ها را بروید (بخش «راه‌اندازی اول»).

**آیفون یا آیپد**

1. [SideStore](https://sidestore.io) را یک بار راه بیندازید ([آموزش](https://hossein9dehghan.github.io/simbridge/sidestore.html)؛ یک بار کامپیوتر و کابل لازم
   است، حدود ۱۵ دقیقه). برنامه را با Apple ID خودتان روی آیفون امضا می‌کند و هر ۷ روز خودش تمدید می‌کند.
2. در SideStore یا AltStore این منبع را اضافه کنید و SimBridge را از آن نصب کنید:
   ```
   https://hossein9dehghan.github.io/simbridge/source.json
   ```
   یا فایل `.ipa` را از کامپیوتر با Sideloadly نصب کنید (بخش بعد).
3. **Settings › Privacy & Security › Developer Mode** را روشن کنید، SimBridge را باز کنید و کد گوشی اندروید را اسکن کنید.

بهتر است برای این کار یک Apple ID جدا بسازید و رمزش را به هیچ‌کس ندهید.

<details>
<summary><b>نصب روی آیفون با Sideloadly (ویندوز یا مک)، قدم‌به‌قدم</b></summary>

[Sideloadly](https://sideloadly.io) فایل `.ipa` را از کامپیوتر نصب می‌کند و با Apple ID شما امضا می‌کند. بار اول حدود ۱۰ دقیقه.

1. **روی کامپیوتر:** Sideloadly را از [sideloadly.io](https://sideloadly.io) دانلود و نصب کنید. روی ویندوز **iTunes** و
   **iCloud** را هم از سایت اپل نصب کنید (نه نسخه‌ی Microsoft Store)؛ Sideloadly درایورهای آن‌ها را لازم دارد.
2. فایل `SimBridge-<version>-<build>.ipa` را از [صفحه‌ی Releases](https://github.com/hossein9dehghan/simbridge/releases/latest) دانلود کنید.
3. آیفون را با کابل وصل کنید، قفلش را باز کنید و وقتی درباره‌ی این کامپیوتر پرسید **Trust** را بزنید.
4. Sideloadly را باز کنید. آیفون زیر **iDevice** دیده می‌شود. فایل `.ipa` را روی آیکون IPA بکشید.
5. **Apple ID** (ایمیل) را بنویسید و **Start** را بزنید. Sideloadly رمز را می‌پرسد و اگر تأیید دومرحله‌ای روشن است، کدی را که
   روی دستگاه‌های اپل شما می‌آید. رمز فقط به اپل می‌رود. یک Apple ID رایگان جداگانه امن‌تر است.
   **Advanced options** را دست نزنید: افزونه‌ها (app extensions) را حذف نکنید، چون ویجت‌ها و منوی Share به آن‌ها نیاز دارند.
6. صبر کنید تا **Done** بیاید. روی آیفون **Settings › General › VPN & Device Management** را باز کنید، روی Apple ID خود بزنید و **Trust** را بزنید.
7. **Settings › Privacy & Security › Developer Mode** را روشن کنید. آیفون ری‌استارت می‌شود؛ بعد از آن **Turn On** را تأیید کنید.
8. SimBridge را باز کنید و کدی را که گوشی اندروید نشان می‌دهد اسکن کنید.

**هر ۷ روز** امضای Apple ID رایگان تمام می‌شود و SimBridge تا نصب دوباره باز نمی‌شود. قدم‌های ۳ تا ۵ را با همان فایل (یا نسخه‌ی
جدیدتر) تکرار کنید: داده‌ها و جفت‌شدن برنامه می‌ماند. Sideloadly می‌تواند خودش هم این کار را بکند: **Automatic Refresh** را
تیک بزنید، کامپیوتر را روشن و Sideloadly را باز نگه دارید، و آیفون در همان Wi‑Fi باشد (همگام‌سازی Wi‑Fi باید روشن باشد: در
Finder روی مک یا iTunes روی ویندوز، آیفون را انتخاب کنید و «Show this iPhone when on Wi‑Fi» را تیک بزنید).

خوب است بدانید: Apple ID رایگان هم‌زمان ۳ برنامه‌ی نصب‌شده با این روش دارد و هر هفته ۱۰ شناسه‌ی برنامه می‌سازد؛ SimBridge
۳ شناسه می‌گیرد (برنامه، ویجت‌ها و منوی Share).

</details>

**گوشی اندرویدی دوم:** همان `.apk` را نصب کنید، **این گوشی دوم است** را بزنید و کد گوشی سیم‌کارت‌دار را اسکن کنید.

## ساختار مخزن

| پوشه | محتوا |
|---|---|
| [`android/`](android) | پروژه‌ی Android Studio (Kotlin، Jetpack Compose). ماژول‌ها: `app` (برنامه، کمک‌برنامه‌ی shell، جفت شدن Wireless debugging)، `link` (سمت گوشی سیم‌کارت‌دار: ارتباط، تماس، پیامک، صدا، Opus به زبان C)، `remote` (نقش گوشی دوم). |
| [`ios/`](ios) | برنامه‌ی آیفون و آیپد (SwiftUI). `project.yml` تعریف XcodeGen است و `.xcodeproj` از روی آن ساخته می‌شود. |
| [`protocol/`](protocol) | پروتکل: `simbridge.proto`، یک سند برای هر بخش، بسته‌های Kotlin و Swift، و test vector‌ها. |
| [`scripts/`](scripts) | اسکریپت‌های مک: `package.sh` (فایل IPA و APK و منبع SideStore)، `renew-iphone.sh` (تمدید امضای آیفون)، `phase0.sh` (آزمون صدا). |
| [`site/`](site) | صفحه‌ی نصب، که `.github/workflows/pages.yml` آن را در GitHub Pages منتشر می‌کند. |
| [`docs/`](docs) | تصویرها، سیستم طراحی، امکانات هر نسخه‌ی اندروید، و قالب پشتیبان رمزشده. |

## ساختن و نصب

اول مخزن را بگیرید:

```bash
git clone https://github.com/hossein9dehghan/simbridge.git && cd simbridge
```

### ۱. برنامه‌ی اندروید (گوشی سیم‌کارت‌دار و گوشی دوم)

پوشه‌ی `android` را در Android Studio باز کنید و `app` را اجرا کنید، یا در ترمینال:

```bash
cd android && ./gradlew :app:assembleDebug
```

فایل APK در `android/app/build/outputs/apk/debug/app-debug.apk` ساخته می‌شود. آن را با Android Studio، با `adb install -r` از راه
USB، یا با کپی فایل روی گوشی و باز کردنش نصب کنید (برای برنامه‌ی Files اجازه‌ی «نصب برنامه‌های ناشناس» را بدهید). همین APK روی
گوشی سیم‌کارت‌دار و، اگر دارید، روی گوشی دوم نصب می‌شود.

### ۲. برنامه‌ی آیفون

```bash
brew install xcodegen
cd ios && xcodegen generate && open SimBridge.xcodeproj
```

1. در Xcode › Settings › Accounts با Apple ID خود وارد شوید.
2. هر سه target (`SimBridge`، `SimBridgeWidgets`، `SimBridgeShare`) را انتخاب کنید › **Signing & Capabilities** › تیک
   **Automatically manage signing** را بزنید و تیم خود را انتخاب کنید. در هر سه، زیر **App Groups**، کنار
   `group.dev.simbridge.ios` تیک خورده باشد.
3. **شناسه‌ی برنامه (bundle ID) در اپل باید یکتا باشد.** اگر Xcode گفت `dev.simbridge.ios` در دسترس نیست، شناسه‌ی خودتان را
   جایگزین کنید (مثلاً `com.yourname.simbridge`):

   ```bash
   cd ios && grep -rlE "dev\.simbridge\.ios" project.yml SimBridge SimBridgeShare SimBridgeWidgets | xargs sed -i '' 's/dev\.simbridge\.ios/com.yourname.simbridge/g' && xcodegen generate
   ```

4. آیفون را با کابل وصل کنید، آن را مقصد بگذارید و **Run** را بزنید. روی آیفون در Settings › General › VPN & Device Management
   به برنامه‌نویس اجازه بدهید، و اگر iOS خواست **Developer Mode** را روشن کنید (Settings › Privacy & Security).

با Apple ID رایگان، iOS بعد از **۷ روز** برنامه را تا نصب دوباره باز نمی‌کند. بخش بعد این کار را خودکار می‌کند.

### ۳. تمدید خودکار هر ۷ روز (Apple ID رایگان)

[`scripts/renew-iphone.sh`](scripts/renew-iphone.sh) کد آیفون را می‌سازد و دوباره با Wi‑Fi یا کابل نصب می‌کند؛ داده‌های برنامه
می‌ماند. شناسه‌ی آیفون را پیدا کنید و یک بار نصبش کنید:

```bash
xcrun devicectl list devices
```

```bash
SIMBRIDGE_IPHONE=<identifier> scripts/renew-iphone.sh --install
```

هر ۴ ساعت نگاه می‌کند و وقتی سه روز از آخرین تمدید گذشته باشد دوباره نصب می‌کند. آیفون باید یک بار با کابل با مک جفت شده باشد
و بعد در همان Wi‑Fi باشد. گزارش: `~/Library/Logs/SimBridge/renew.log`.

- `scripts/renew-iphone.sh --update`: کد تازه را دوباره کپی و همین حالا نصب می‌کند (بعد از گرفتن نسخه‌ی جدید).
- `scripts/renew-iphone.sh --uninstall`: حذف تمدید خودکار.

### ۴. بسته برای دوستان (IPA، APK، SideStore)

```bash
scripts/package.sh <build-number> [https://where.the.files.will.be]
```

در `dist/<build-number>/` می‌سازد: فایل IPA بدون امضای شما (هر کس با Apple ID خودش امضا می‌کند، مثلاً در
[SideStore](https://sidestore.io) یا AltStore)، APK، چک‌سام SHA-256، منبع SideStore/AltStore و یک صفحه‌ی نصب. چیزی بارگذاری
نمی‌شود. با `ANDROID=release` و متغیرهای `SIMBRIDGE_KEYSTORE`، `SIMBRIDGE_KEYSTORE_PASS` و `SIMBRIDGE_KEY_ALIAS`، APK نسخه‌ی
release با کلید خودتان است.

## راه‌اندازی اول روی گوشی‌ها

1. **گوشی سیم‌کارت‌دار:** SimBridge را باز کنید و **«این گوشی سیم‌کارت دارد»** را بزنید. مجوزها یکی‌یکی و با دلیل پرسیده می‌شوند:
   دستگاه‌های نزدیک، پیامک، تلفن، تاریخچه‌ی تماس، مخاطبین (اختیاری)، اعلان‌ها. هر کدام را می‌شود رد کرد؛ فقط همان بخش خاموش می‌ماند.
2. **روشنش کنید** و اجازه‌ی کار در پس‌زمینه را بدهید. روی سامسونگ آن را در Settings › Battery › Background usage limits ›
   **Never sleeping apps** هم اضافه کنید.
3. **جفت کردن:** بلوتوث را روشن کنید. روی آیفون SimBridge را باز کنید و کدی را که گوشی اندروید نشان می‌دهد اسکن کنید. کد یک بار
   و پنج دقیقه کار می‌کند؛ به کسی نشانش ندهید.
4. اختیاری، روی گوشی سیم‌کارت‌دار: **صدای تماس** (بخش بعد)، و کلیدی که اجازه می‌دهد آیفون پیامک را خوانده کند یا روی اندروید پاک کند.


## صدای تماس (اندروید ۱۱ و بالاتر)

یک بار، حدود ده دقیقه، روی گوشی سیم‌کارت‌دار. صفحه‌ی **«راه‌اندازی صدای تماس»** در برنامه همین قدم‌ها را با تصویر نشان می‌دهد.

1. به یک Wi‑Fi مطمئن وصل شوید (اینترنت لازم نیست).
2. اجازه‌ی اعلان را به SimBridge بدهید: کد جفت شدن در اعلان آن وارد می‌شود.
3. **Developer options** را ظاهر کنید: Settings › About phone (روی سامسونگ › Software information) › هفت بار روی **Build number** بزنید.
4. در Developer options، **Wireless debugging** را روشن کنید و **Always allow on this network** را تیک بزنید.
5. در SimBridge **برای کد آماده‌ام** را بزنید. بعد در Wireless debugging روی **Pair device with pairing code** بزنید،
   پنجره را باز بگذارید و شش رقم را در اعلان SimBridge بنویسید.
6. SimBridge کمک‌برنامه را راه می‌اندازد و می‌گوید **«صدای تماس آماده است»**. بعد از ری‌استارت هم خودش دوباره راهش می‌اندازد.

تا Wireless debugging روشن است، کامپیوترهایی که قبلاً با این گوشی جفت کرده‌اید در همان شبکه می‌توانند به آن وصل شوند. برای
برگرداندن همه‌چیز: صدای تماس را در برنامه خاموش کنید، SimBridge را از Wireless debugging › Paired devices حذف کنید و Developer
options را خاموش کنید.

ساکت شدن گوشی خود اندروید در تماس به مدل گوشی بستگی دارد. روی گوشی‌ای که با آن امتحان شده کار می‌کند؛ روی Galaxy A70 (اندروید ۱۱) صدا در هر دو
جهت به آیفون می‌رسد، ولی گوشی A70 هنوز ساکت نمی‌شود.

## امنیت و حریم خصوصی

- **بدون سرور، بدون حساب، بدون آمارگیری، بدون تبلیغ.** داده از یک دستگاه شما به دستگاه دیگرتان می‌رود و همان‌جا می‌ماند.
- همه‌ی پیام‌ها بین دو دستگاه جفت‌شده رمز می‌شوند؛ کلیدها در Secure Enclave و Android Keystore می‌مانند. با جدا کردن جفت در
  هر طرف، کلیدها پاک می‌شوند.
- کمک‌برنامه فقط دسترسی کاربر shell را دارد که کمتر از روت است، و فقط از خود برنامه‌ی SimBridge که با یک رمز مخفی خودش را
  ثابت می‌کند فرمان می‌گیرد.
- در گزارش‌ها هیچ‌وقت متن پیام، شماره، اسم، کد یا کلید نوشته نمی‌شود.
- شماره‌های اضطراری از دستگاه دوم گرفته نمی‌شوند: آن‌ها را با خود گوشی بگیرید.
- برنامه هیچ‌وقت مکالمه را ضبط یا ذخیره نمی‌کند.

مشکل امنیتی را خصوصی گزارش کنید: در همین مخزن GitHub، **Security › Report a vulnerability**، نه در issue عمومی.

## آزمون‌ها

```bash
cd protocol/kotlin && ./gradlew test
```

```bash
cd android && ./gradlew --max-workers=2 :app:testDebugUnitTest :link:testDebugUnitTest :remote:testDebugUnitTest :app:lintDebug
```

```bash
cd ios && xcodegen generate && xcodebuild test -project SimBridge.xcodeproj -scheme SimBridge -destination 'platform=iOS Simulator,name=iPhone 17e'
```

## محدودیت‌های شناخته‌شده

- روی گوشی‌های کمی امتحان شده. صدای تماس و ساکت شدن گوشی به سازنده و مدل بستگی دارد.
- روی اندروید ۸ تا ۱۰ گوشی سیم‌کارت‌دار صدای تماس ندارد (اندروید از ۱۱ اجازه‌ی کمک‌برنامه را می‌دهد).
- iOS برنامه‌ای را که از فهرست برنامه‌های باز بیرون کشیده‌اید بیدار نمی‌کند: SimBridge را در پس‌زمینه نگه دارید.
- برنامه‌ی آیفون در App Store نیست؛ با Apple ID رایگان هر ۷ روز باید دوباره امضا شود.
- کمک‌برنامه از رابط‌های غیرعمومی اندروید استفاده می‌کند؛ نسخه‌های بعدی اندروید ممکن است آن‌ها را عوض کنند.

## نظر و پیشنهاد

SimBridge با هر گوشی تازه‌ای که رویش امتحان می‌شود بهتر می‌شود. لطفاً بگویید برای شما چطور کار کرد، خوب یا بد:

- **[چیزی کار نمی‌کند](https://github.com/hossein9dehghan/simbridge/issues/new?template=bug.yml)**: یک فرم کوتاه. «فرستادن گزارش مشکل» در بخش «درباره» برنامه‌ی اندروید
  گزارشی بدون شماره، اسم و متن پیام می‌سازد.
- **[روی گوشی شما چطور کار می‌کند](https://github.com/hossein9dehghan/simbridge/issues/new?template=phone.yml)**: حتی وقتی همه‌چیز درست است. این از همه مفیدتر است، چون صدای تماس
  به مدل گوشی بستگی دارد.
- **[یک ایده](https://github.com/hossein9dehghan/simbridge/issues/new?template=idea.yml)**: کاری که برنامه می‌تواند بکند، یا بهتر بکند.
- **[پرسش و گفتگو](https://github.com/hossein9dehghan/simbridge/discussions)**: هر چیز دیگر، به فارسی یا انگلیسی.

هیچ‌وقت شماره‌ی تلفن، متن پیام یا کد جفت شدن را منتشر نکنید.

## حمایت از پروژه

SimBridge رایگان است، تبلیغ ندارد و هیچ اطلاعاتی جمع نمی‌کند. اگر به کارتان آمده، کمک مالی شما به ادامه‌ی کار و امتحان روی
گوشی‌های بیشتر کمک می‌کند. ممنون!

<table>
<tr>
<td align="center"><img src="docs/support/usdt-tron.png" width="200" alt="QR: تتر روی ترون"><br><b>تتر · TRON (TRC20)</b><br>کمترین کارمزد</td>
<td align="center"><img src="docs/support/usdt-evm.png" width="200" alt="QR: تتر روی BNB یا اتریوم"><br><b>تتر · BNB Smart Chain (BEP20)<br>یا Ethereum (ERC20)</b></td>
<td align="center"><img src="docs/support/btc.png" width="200" alt="QR: بیت‌کوین"><br><b>بیت‌کوین (BTC)</b></td>
</tr>
</table>

**تتر روی TRON (TRC20)**
```
TYvbbqtZGjSu3Exi5gFE43cq2U95RNmJWr
```
**تتر روی BNB Smart Chain (BEP20) یا Ethereum (ERC20)**: یک آدرس برای هر دو
```
0x00b7b05E0A559C3E047fD32BB98578f61FD2b9bB
```
**بیت‌کوین (BTC)**
```
bc1qcmxexuvtp3jj0t9sxe2ry7gc6sfdndfkkkfhq0
```

**با تتر از داخل ایران:** ساده‌ترین راه، فرستادن **تتر روی شبکه‌ی TRC20** از صرافی‌ای است که در آن حساب دارید (برداشت تتر،
شبکه‌ی TRC20/ترون، و آدرس بالا). کارمزد این شبکه از بقیه کمتر است.

> **فقط با شبکه‌ای که کنار آدرس نوشته شده بفرستید.** ارزی که با شبکه‌ی دیگر فرستاده شود (مثلاً تترِ ترون به آدرس BNB/اتریوم)
> از بین می‌رود و برنمی‌گردد. آدرس را کپی کنید، تایپ نکنید، و پیش از فرستادن چند حرف اول و آخرش را با همین صفحه مقایسه کنید.

ستاره دادن به مخزن، گزارش کار کردن برنامه روی گوشی خودتان و معرفی آن به دوستان هم کمک بزرگی است.

## مشارکت

Issue و pull request خوش‌آمد است: [CONTRIBUTING.md](CONTRIBUTING.md) را ببینید، و برای مشکل امنیتی [SECURITY.md](SECURITY.md) را. قبل از pull request آزمون‌ها را اجرا کنید و این قاعده‌ها را نگه دارید:

- هیچ کد GPL، LGPL یا AGPL (پروژه MIT است و باید با فروشگاه‌های برنامه سازگار بماند).
- هیچ گزارشی متن پیام، شماره، اسم، کد یا کلید را ننویسد.
- کد خودتان را بنویسید؛ اگر از کد پروژه‌ی دیگری الگو گرفتید، آن را در [`android/NOTICE`](android/NOTICE) بنویسید.
- اگر روی گوشی تازه‌ای امتحان کردید، «فرستادن گزارش مشکل» در بخش «درباره» برنامه‌ی اندروید (که شماره و اسم را پاک می‌کند) خیلی کمک می‌کند.

## مجوز

SimBridge با [مجوز MIT](LICENSE) منتشر شده است.

بخش‌های دیگران مجوز خودشان را دارند: libopus و Protocol Buffers (BSD-3-Clause)، swift-protobuf (Apache-2.0 با Runtime Library
Exception)، AndroidX و Kotlin و ZXing (Apache-2.0)، کدی که از BoringSSL، پروژه‌ی متن‌باز اندروید و scrcpy پیروی می‌کند
(Apache-2.0)، و فونت وزیرمتن (SIL Open Font License 1.1). فهرست کامل و متن‌ها: [`android/NOTICE`](android/NOTICE).

Android علامت تجاری Google LLC است و iPhone، iPad و iOS علامت تجاری Apple Inc. این پروژه به آن‌ها وابسته نیست و از طرف آن‌ها
تأیید نشده است.

</div>
