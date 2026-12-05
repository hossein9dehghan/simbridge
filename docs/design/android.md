# SimBridge design system (Android)

One family with the iPhone app ([README.md](README.md)): ink and paper, neutral grays, hue only with a meaning, one line carried between two
phones. Source of truth: `android/app/src/main/java/dev/simbridge/ui`. This file has what differs and why.

## What this app is

The phone that holds the SIM. Most people set it up once, put it away, and open it only when something is wrong. So Home answers one
question ("is everything ready?") and shows at most one thing to do.

## The line on Android

On the iPhone the connection sheet draws the black card of the Android phone, the line, and the white card of the iPhone. Here that drawing **is
Home**: this phone's ink card (name, battery, SIMs), the line, and a paper card for every paired iPhone. The grammar is the same: solid is carried,
dotted is looking (a stretch travels along it), cut is lost. Used in:

| Where | How |
|---|---|
| Home | `Stem` between `DeviceCard` and each iPhone |
| Welcome, paired | `BridgeHero`; drawn solid once after pairing |
| Setup and the call audio guide | the steps hang on the line: solid after a done step, dotted after an open one |
| Paired iPhones | `LinkMark` per iPhone; dotted and large when there is none yet |
| What the helper changes | two phones and the line between them |

Not in settings rows, buttons, permissions, dialogs or About.

## Home: state and the one thing to do

`model/Mapping.kt` (no Android types, tested by `MappingTest`) turns `Facts` into a headline, a line state and at most one task. Order of tasks:
turn on, restart, allow Bluetooth, turn on Bluetooth, read the list again, pair, battery use restricted, missing permissions, battery exemption, call audio.
"Everything is ready" needs a connected iPhone, call audio ready and nothing missing. Contacts (reading and saving) and notifications are the user's choice and never a task;
call audio and the battery exemption can be put off ("Not now"). Without the exemption Home does not say "You can leave this phone where it is" but that
messages may come late; a restricted app cannot be put off.

The server's side gives its reasons as English sentences. Known beginnings are mapped to our own texts (a test fails if they change in the
source); the sentences themselves appear only under "Technical details".

## Screens

Home, Welcome (first start only), Setup (4 steps), Permissions (9 steps and full call control), Paired iPhones, Call audio (status, what it needs,
test, after a restart, technical details), Internet sharing, Files, Blocked callers and later messages, Notifications on iPhone, Privacy, Set up call audio (6 steps with pictures), Check-up, When this phone sleeps,
Connection history, About, licence texts; `SendActivity` ("Send to iPhone" in other apps' share sheets) is a page of its own; `PairActivity` is separate because its window is secure. `MainActivity` only passes the notifications of the shell server on to Call audio.

Back closes the last page, on Home it leaves the app; the page shrinks under the back gesture. A page is never in the stack twice.

## Check-up

`CheckupScreen`, from Home (with the number of things that need the user; notes are not counted). What is missing stands first, one card each: name, how bad in
words ("Does not work", "Works, but not reliably", "Good to know"), what does not work because of it in the words of the page that fixes it, one button that leads
there. Then one group with everything that is fine, then the test call as four steps. Problems have the warning color and the triangle, warnings the triangle, notes the
circle; the words say it too. The judgement is `checkup/Checkup.kt` (no Android types), the same report the iPhone gets as numbers; `model/CheckupUi.kt` has words and buttons.
Nothing is changed by looking. The "Find this phone" notification is from `:link`, with the same words on the lock screen; it holds nothing personal.

## Calls without sound

When the helper is gone and only the user can bring it back, a notification says so in the words of the call audio page, with one button that leads to the switch that helps ("Turn on Wi‑Fi" opens Android's
panel). Not for what comes back by itself, and after a minute at the earliest, except when a call rings. Internet sharing offers to start the helper before Android's hotspot page is opened, while Wi-Fi is there.

## Silent during a call

While a call is on the iPhone and this phone is silent, a notification says so ("Your iPhone has this call"), why pressing Speaker or a volume button changes nothing, that emergency calls are
never silenced, and has one action, "Continue on this phone". It makes no sound, is shown on the lock screen, and holds no name or number. It is gone two seconds after the silence, at once with the call.

## While this phone sleeps

`SleepScreen`, from Home, Permissions, Setup and "Android did not start SimBridge". The reason stands first; Android's question comes from its one button,
once (`BatteryState.NOT_ASKED`), afterwards the button opens Android's list. Restricted battery use leads to the app's page. Everything is read again in
onResume. If a page is missing on a phone, the next more general one opens. On Samsung phones two drawn pages show "Never sleeping apps"; SimBridge
cannot read that list and says so. "Not now" is forgotten once the exemption is there, so that losing it is said again.

## Internet sharing

`SharingScreen`, from Home. One card: state, sentence, switch; without the helper, or when it failed, a button to the helper and to Android's own page instead.
Costs and what happens to Wi-Fi stand below it; a phone that is on Wi-Fi and would lose it is asked first. Password hidden until "Show", the joining code until it is
asked for; both are hidden again when the page is left (`remember`, never saved), and the window is secure while the page is open. Name and password read from left to right.
Timer: never (default), 30 minutes, 1, 2, 4 hours. No line drawing here: the hotspot is not the connection.

## Connection history

Paired iPhones › Technical details. `SimBridgeLink.history`, read off the main thread when the page opens, in plain language with this phone's time, by
day, the newest first, 50 at a time. No numbers, names or text, and the page says so. "Share" opens Android's share sheet with `historyText` (English, so
that a report reads the same everywhere); if the app was left before the text was read, no sheet opens. The page says that times of contact are in it.

## Files, rules, notifications, privacy (2026-11-24)

- **Files**: what needs an answer stands first, one card each, two buttons; then what is on its way with a bar and Cancel; then what is over, until it is removed. "Accept without asking" is off. Names of files are
  shown here and in the notification, never on the lock screen. `SendActivity` copies nothing before an iPhone was tapped, also when there is only one.
- **Blocked callers, later messages**: counts only; numbers and texts are the iPhone's business. The screening role is asked for by one button, below what it does and what it displaces.
- **Notifications on iPhone**: switching on is a question that says whose words may be in them; then Android's access (with the "Restricted setting" step in words), then each app by its own switch, the chosen ones first when the page opens. Codes of an app are a
  second question.
- **Privacy**: numbers live (once a second while open), each with what it can and cannot prove. It does not claim that Android could prove a zero over Wi-Fi.
- **Renew the helper's pairing**: the guide at its step "Pair", with a sentence that nothing is switched off meanwhile.
- **Renew the pairing by itself**: a switch under "After a restart", off; switching on is a question that says what it extends, when it happens and how it ends. Below the switch: not needed yet, last renewed, or that it did not work (the warning then counts).
- Home has them in a group of their own between the settings and Check-up; only Files can be marked (an answer is needed).

## Tokens

`theme/Palette.kt` has the iPhone's values (light, dark, and both with more contrast, which Android 14 and later report). `ContrastTest` computes every
pair that is used: text at least 4.5:1 (primary text 7:1), glyphs, lines and switches at least 3:1. The device card is ink in both modes.

- Type: the system font. Titles are drawn 14 % wider (`TextGeometricTransform`), the nearest thing to SF Pro Expanded without shipping a font.
  Persian: Vazirmatn (three weights of the "non-Latin" cut), taller line height, no widening. Sizes 34/32/24/22 display, 20/17/15 titles, 17/15/13 text.
- Space: margin 20, cards 20 inside, groups 16, 12 between cards. Column at most 560 dp. Radius 28 (cards, buttons), 22 (groups), 12.
- Targets: rows 56 to 60 dp, buttons 48, 52, 56 dp. `AccessibilityTest` measures every clickable thing.
- Icons: `Glyphs`, our own, one round 1.9 stroke like the line. Back and chevron mirror; SIM, signal, battery, phones and the mark do not.
- Material 3 supplies buttons, switch, dialogs and progress; the color scheme is built from the palette, dynamic color is not used.
- Motion: pages slide a twelfth of the width, the searching line travels. All of it stands still when Android's animations are off.
- Font scale 2.0: rows stack, the stem's words move into the card, text never truncates. Only words inside pictures and badges keep their size,
  and the same words stand beside them.

## Words

As in README.md. "Helper" is the shell server, "connection" is the link. Wireless debugging is called by Android's own name, explained honestly: what the
helper does, why this door, what to know, how to undo it. After a restart the connection comes back by itself once the phone was unlocked, call audio too
if the user allowed SimBridge to turn on Wireless debugging; "After a restart of this phone" says what comes back and what does not. Not promised: that
call audio works on this phone's model, that Android or Samsung never closes SimBridge.
The English names in the pictures are AOSP's, and Samsung's in the battery guide; Samsung's Persian names differ in places (check on the phone).

## Privacy of the screens

Nothing here reads a number, a person's name or a message: carrier names and signal, and on "Internet sharing" the hotspot's own name and password. The pairing window is `FLAG_SECURE`; its picture is read only while
drawing, no Compose state that can be saved holds it, and it is excluded from content capture.

## Build

Compose BOM 2025.02.00 (Material 3), Activity 1.10.1, compose plugin 2.1.0: the newest that this project's AGP 8.7.3 and SDK 35 take without other updates.
No navigation, icon or ViewModel library. The release build shrinks the libraries only (`proguard-rules.pro`: our own code and protobuf are kept whole, nothing
is renamed); the debug build is not shrunk. Licence texts are packed from `android/NOTICE`, `LICENSE-Apache-2.0.txt` and `app/src/main/OFL-1.1.txt` at
build time. Removed from the merged manifest: the exported profile receiver and the emoji font initializer, which would ask Google's services for a font.

## Pictures of the screens

`cd android && ./gradlew :app:testDebugUnitTest -Pscreenshots --tests '*screenshots*'` draws every screen and state into
`app/build/screenshots` (Robolectric and Roborazzi, test only; `-Ponly=home,pair` for some; the first run loads 200 MB) and runs `AccessibilityTest` and
`DialogTest` (taps through the whole app); `SleepAndroidTest` (battery, history). Sources in `app/src/screenshots`; without the property nothing of it is
built. Names:
`<screen>-<en|fa>-<light|dark>[-xl][-long].png`; `xl` is font scale 2.0, `long` the whole page. Robolectric's Latin font is Roboto, not Samsung's,
and its pictures of dialogs lack the dimming and the side margins.

## Open

App icon and name (U-01): the launcher icon is the same placeholder mark as on the iPhone. Review on the test phone (U-13). The helper's notification is translated
(`soundNotice`); the one that asks for the Wireless debugging code (`AdbSetupService`) is still English, it lives outside `ui`.
