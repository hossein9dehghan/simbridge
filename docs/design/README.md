# SimBridge design system (iOS)

Source of truth is the code in `ios/SimBridge/DesignSystem`. Screenshots are in `review/` (last section).

## Idea: an iPhone, in black and white

Decision D15: what an iPhone user knows already. Standard controls, standard places, the system font. If iOS has a way to show something,
that is how it is shown here. The only thing of our own is the color: black and white (D8).

- **Ink is the accent** (paper in dark mode): tint, outgoing bubbles, unread dots, tab badges. Switches keep the system's green: black or white tracks looked switched off.
- **Hue means something.** Call green, danger red, success green, warning amber. Nothing else is colored.
- **Never color alone.** Every state also has a shape, a symbol or a word. A missed call says "Missed".
- **Never two signals for health.** A healthy connection is one monochrome symbol. Words and hue appear only when something needs attention.
- No signature elements on everyday screens. The picture of the two phones (`BridgeHero`) is on the welcome screen only.
- Standard patterns, no other product's look, no private assets of Apple: SF Symbols and public controls.

## Type

The system font at its normal width, through text styles (`.font(.headline)`), so everything scales with Dynamic Type. Persian uses the system's
Persian letters. No font is bundled. Fixed sizes only where iOS has them: keypad keys, call buttons, letters in avatars.

## Color tokens

Values are in `Assets.xcassets`, written by `ios/scripts/generate-colors.py`, which also checks contrast. Views use `Palette.*`, or the system's own
colors by using standard lists. Grouped lists keep the system's backgrounds.

| Token | Light | Dark | Use |
|---|---|---|---|
| AccentColor, BrandFill | `0B0B0B` | `FFFFFF` | tint, primary button, outgoing bubble, unread |
| OnBrand | `FFFFFF` | `0B0B0B` | content on BrandFill |
| Background / GroupedBackground | `FFFFFF` / `F2F2F2` | `000000` | own canvases |
| Surface / SurfaceMuted | `FFFFFF` / `E9E9E9` | `1C1C1C` / `2C2C2C` | round actions, idle send button |
| TextPrimary / Secondary / Tertiary | `0B0B0B` / `636363` / `676767` | `F7F7F7` / `A6A6A6` / `9A9A9A` | |
| BubbleIncoming | `E9E9E9` | `262626` | |
| KeypadKey | `E4E4E4` | `333333` | keys |
| SidebarChoice | `0B0B0B` | `737373` | the chosen tab of an iPad's sidebar, whose words the system makes white |
| IconTile | `3A3A3A` | `4A4A4A` | the square in front of a settings row |
| Success / Warning / Danger | `0A7043` / `8A5200` / `C4222C` | `43D17F` / `FFB648` / `FF6A66` | state in words and symbols |
| CallGreen / DangerFill | `1C9A45` / `CF2832` | `22A44C` / `D33038` | fills with a white glyph |

Each has variants for Increase Contrast. Computed: text 4.5:1 or more on every surface token, primary text 14:1 or more, white glyphs 3.2:1 or more
(5.2:1 or more with Increase Contrast).

## Screens

| Screen | As on an iPhone |
|---|---|
| Tabs | Messages, Calls, Contacts, Keypad, Settings. Ink badges (`UITabBarAppearance`). The notice about the connection is a tab bar accessory |
| Messages | large title, search, pinned conversations as circles, dot, name, time, chevron, two lines. Swipe: read, pin, delete. New message floats above the tab bar |
| Conversation | name beside the back button (not in the middle), round bubbles of 18 pt, "Delivered" under the last. Plus button: later, or a photo or file for the Android phone (never to the person). SIM at the beginning of the field. Touch and hold send: Send Later. A text that waits has a dashed outline, as in Messages. Pictures of an MMS above its text, sender names in groups, no field in groups |
| Calls | All / Missed in the bar, missed in red, info button, swipe to delete or to write |
| Keypad | a tab. Number on top (system Copy and Paste), the person it may be, keys, green button, SIM left of it when there are two, delete right of it |
| Contacts | letters, section index of the system, monograms, a word for where each is kept, filter All / iPhone / Android in the bar |
| Contact, call detail | picture, name, round actions, grouped list |
| In a call | name on top, two rows of three round buttons with the red one in the middle of the second; the keypad takes their place. "Android" hands the call over, "Continue Here" takes it back, the arrow hides the screen |
| Settings | the Android phone where the owner is in Settings, then grouped rows |
| Files, Scheduled Texts, Blocked, Android Notifications, Privacy | grouped lists in Settings. What waits for an answer is a badge on Settings |
| Controls | the switches of the Android phone as glass buttons, as in Control Center but the system's own; ink when on. Ringer, media, network and restart as rows. Airplane mode there is a quiet line at the top of Messages, Calls and Contacts with Turn Off |
| A ringing call | a bar above the tab bar, "Reject with a Text": the rest is CallKit's |
| Connection | one grouped list, also as a sheet from the toolbar symbol |

**Keypad.** Why a tab and not a sheet: it is where the Phone app has it, always one touch away at the bottom, and it needs no button that floats over
the list of calls. Keys are 75 to 86 pt (`KeypadLayout`), smaller only where the height is not there. Always left to right. They act when touched.
Holding 0 types +; holding delete clears. Digits find people by number and, with the letters on the keys, by name. Tones are made by the app
(setting), never during a call. Keys do not grow with Dynamic Type; they show the large content viewer.

## iPad

The same app with more room, as Apple's own on an iPad. A narrow window is the iPhone's app; nothing is asked of the device, only of the window.

| Screen | In a wide window |
|---|---|
| Tabs | the bar at the top, or the sidebar (the system's switch between them) |
| Messages, Contacts, Calls, Settings | list (320 to 420 pt) and page side by side, a hairline between them; nothing chosen: a symbol and a sentence. Chosen: the system's gray, also behind a pinned conversation. No chevrons |
| Conversation | bubbles at both edges, at most 560 pt; the field is as wide as the column |
| Contact, call, pages of Settings | a column of 680 pt in the middle |
| Calls | a row shows its details; the button to call is there |
| Keypad, welcome, In a call | a column in the middle; the arrow that hides the call is in the corner of the window |
| Connection notice, ringing call, return to the call | capsules of 480 and 360 pt |
| A call without CallKit | a glass banner at the top, as iPadOS shows calls, with Decline and Answer |
| Sheets | the system's form sheet |

Pointer: keys, pinned conversations and round buttons answer it (`hoverEffect`, interactive glass). Everything with a swipe has it in the context menu too.

## Components

`AvatarView` (picture, two letters, or a silhouette, on gray), `SimBadge` (number in a small square, SIM 1 solid, SIM 2 outlined), `ConnectionSymbol`,
`ConnectionAccessory`, `CircleActionButton`, `IconTile` and `SettingsLabel`, `EmptyStateView` (`ContentUnavailableView`), `PrimaryButton`,
`SecondaryButton`, `KeypadGrid`.

Avatar letters: "Maya Chen" is MC, a single name gives two letters, Persian the first two letters of the first name joined («مر»). Titles do not count.

## Rest

- Spacing: 4 pt scale (`Spacing`), margin 16. Minimum touch target 44.
- Liquid Glass is the system's (`glassSurface`, `.glass`, `.glassProminent`), for controls only, never on rows and never on other glass: composer, field of a new message, floating
  buttons, keypad and call buttons, round actions of a person, return-to-call bar. Tinted only for call, end, and a switched-on call button. Keypad keys lie on a gray disk: clear glass on plain white is hardly seen.
- Content flows under every bar and fades there (`softEdges()`); bars have no background, the tab bar stays. Headings scroll with their list.
- A connection that is gone for less than 5 s is not shown.
- At accessibility sizes rows stack instead of truncating, pinned conversations become rows, numbers break at a space.
- Motion: `withMotion`, a cross-fade with Reduce Motion. Haptics: keys, copy, send, call, pairing, failed message. Nothing on navigation.
- Writing: English first, Persian second. Say what happened and what to do; no protocol words. Do not promise what is not proven. Persian uses ZWNJ and
  Persian digits, phone numbers are isolated left to right. "Wi‑Fi" has a non-breaking hyphen (U+2011). Sample names and numbers are invented.

## Screenshots

`review/<screen>-<en|fa>-<light|dark>.jpg`, with prefix `xl-` for accessibility-extra-large text, `contrast-` for Increase Contrast, and `17e-` and
`air-` for other sizes.

Of the present design (2026-11-24): in English and light `onboarding`, `permissions`, `paired`, `messages`, `conversation`, `newMessage`, `calls`, `contacts`, `dialer`, `dialerMatches`, `inCall`, `settings`, `notifications`, `backup`;
in Persian and dark `settings`, `notifications`, `backup`. **All others were made before the native redesign and are not how the app looks.** The rest of the set takes about 10 minutes on a Mac that stays awake.

```sh
ios/scripts/screenshots.sh <simulator-udid>                              # everything
ONLY='^dialer' ios/scripts/screenshots.sh <simulator-udid>               # some
COMBOS='en-light fa-dark' ios/scripts/screenshots.sh <simulator-udid>    # two looks of everything
ios/scripts/screenshots.sh <simulator-udid> docs/design/review 17e       # short set, other size
ios/scripts/ui-tests.sh <ipad-udid> shape-landscape                      # turn the iPad (portrait, landscape) ...
ios/scripts/screenshots.sh <ipad-udid> docs/design/review ipad-landscape # ... and its set
SB_PICTURES=<folder> ios/scripts/ui-tests.sh <ipad-udid> ipad test5Narrow # narrow windows
```
