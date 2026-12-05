# SimBridge device requests, version 1

Normative, with `transport.md`. R = Android, I = iPhone. Three things that I asks of the phone itself: to ring so that it is found, to run a service
code of the carrier, and to say what its setup lacks.

## For all three

- An R that does not know a request answers UNSUPPORTED; I then hides that feature until R is updated. An I that never asks gets none of these messages.
- The answer to a request is a **state** (`in_reply_to`), at once: R never waits for Android or the carrier before it answers.
- R sends later states without `in_reply_to`, on the active session and **only if I asked for that kind on that session** (UssdState: for that `client_id`).
  They need no Ack: R does not wait for one and I sends none (`sync.md` has the reason). Only the newest counts. A state lost with
  its session is not resent: I asks again on each new active session while it still shows it.
- Errors: INVALID_ARGUMENT for an unknown action or a broken rule, BUSY for a limit, PERMISSION_DENIED for a missing Android permission.

## Ringing the Android phone

- **RingDevice**: GET asks, START begins, STOP ends. The answer is **RingState**.
- R plays a sound on the alarm stream at full volume, also when the phone is silent, for at most **60 s**; then it stops by itself. R never asks for more: the limit does
  not move when START is repeated while it rings.
- It stops at a touch of the phone: its notification, SimBridge opened, the phone unlocked, or a volume key. It also stops when a call comes, with the process, and when the
  link is switched off. A lost session does not stop it.
- R puts the alarm volume back, also after its process died in between (then only if it is still what R had set).
- `may_be_silent`: R can see that the phone might not be heard (Do not disturb in a mode that silences alarms, or the volume stayed low). I says so and does not
  promise a sound.
- BUSY: a call is live, or more than 6 START in 10 minutes from one iPhone. GET and STOP are free. I sends START only for the user's touch and never repeats one by itself.
- States: on every change, so also when somebody stopped it on the phone (`ON_PHONE`: it was found).

## USSD

A code of the carrier (`*140#`) is sent with Android's `TelephonyManager.sendUssdRequest`.

- **One answer only.** Android gives apps the first answer and no way to reply to it. A menu is shown as text, and the next choice must be dialled as a code of its own
  (`*140*1#`). I says so. What happens to a menu that the carrier keeps open differs between phones; Android may show its own window.
- **UssdRequest RUN** is answered with **UssdState** RUNNING, or with FAILED at once; ANSWERED or FAILED follows. After 60 s without an answer it is
  FAILED with TIMEOUT, and final: a later answer is dropped. An answered or failed code is never run again by R itself.
- **Once only**: these codes can cost money. A RUN with a `client_id` that R knows runs nothing and is answered with its state. After a lost session I sends
  **GET**, never RUN. GET for an id R does not know (its process ended, or more than 10 minutes passed): NOT_FOUND, and I says that the outcome is unknown. A new RUN only by the user.
- **Codes**: at most 100 characters: `*`, `**`, `#`, `##` or `*#`, then digits, then any number of `*` with or without digits, then one `#` (so no `#` in the middle, which would
  be a code and a number to call). Anything else is INVALID_ARGUMENT. Never relayed, with no flag that could change it (INVALID_ARGUMENT): emergency numbers with or without `*` and `#` around them; codes that change or unblock a PIN or the barring password (`**03`, `**04`, `**042`, `**05`, `**052`,
  also with one `*` or `#`); `*#06#`, and `*2767*`… (some phones erase themselves).
- **Codes that change a service** of the SIM need `changes_service`: those of 3GPP TS 22.030 (`*`, `**`, `#` or `##` and then 002 004 21 61 62 67, 33 330 331 332 333 35 351 353,
  43, 30 31 76 77 300, 37 66 75). Without it: FAILED with CHANGES_SERVICE, nothing is run and the id is not remembered. I shows before every such code what it changes, and
  sets the flag only for a yes to that. Asking (`*#21#`) is free. **Carriers have codes of their own** that R cannot know; I asks before every code that is not a saved one, with the code in full.
- BUSY: another code runs (also one that timed out, until Android answers or 120 s passed), a call is live, or more than 10 RUN in 10 minutes from one iPhone.
  NOT_FOUND: no such SIM. PERMISSION_DENIED: no CALL_PHONE. UNSUPPORTED: no telephony.
- **Privacy**: code and text go only over the encrypted session. R keeps them in memory, at most 10 minutes and 20 entries, and forgets an iPhone's when it is unpaired. Neither is logged, stored or put in a notification
  or an Error. I stores an answer only if the user saves it.

## Check-up

- **CheckupRequest** is answered with **CheckupReport**: everything that SimBridge on Android needs, as numbers. No text for users, no names, no phone numbers, no network names, no keys.
- R sends a new whole report on a change that it hears of, at most one every 2 s, the last one never left out. Some things R only sees when it looks, so I asks again
  when its page opens and when the user pulls. A report is cheap; R starts nothing for it.
- Every `check` that R knows is in it, also the good ones. I shows the ones that are not OK in R's order, then "all the rest is fine". A `check`, `severity` or `reason` that I does not know is
  shown by its severity alone ("Something else on the Android phone needs attention: open SimBridge there"); an unknown severity counts as WARNING.
- I's words say what is missing, what does not work because of it, and where to fix it. **Nothing is fixed from afar**: permissions and settings are the Android phone's user's. R's
  app has the same report as a screen ("Check-up") with the buttons.
- A missing choice of the user (`SAVE_CONTACTS`, `SWITCHED_OFF_HERE`) is a NOTE, never a PROBLEM.
- `HELPER` with OLD_VERSION is a NOTE: it works, and makes room by itself.
- `HELPER_KEY`: Android forgets a computer's adb key 7 days (by default) after its pairing or its last connection over a cable, unless "Disable adb authorization timeout" is on; a connection over Wi-Fi does not renew it
  (read in AOSP's sources, not seen on a phone). `value` is the age as R knows it: since the pairing. OK under 5 days, EXPIRES_SOON from 5, also above 7 (it is probably forgotten, and that shows only when the helper has to start again). R cannot
  read Android's own date. Pairing again makes it 0; nothing that works stops for it. If the user of the Android phone switched it on there, SimBridge renews it by itself every few days; then `value` just stays small.
- `CALL_CAPTURE`, `CALL_INJECTION`: what the last call with sound used on this phone and Android version; NOT_TRIED before the first. That they work is not proof that they sound well.
- `CALL_SILENCE`: NOT_CONFIRMED until a way to silence this model was found (`audio.md`); NOT_AVAILABLE as a WARNING when every way was tried and the call goes on with none: the Android phone plays the call too.
- **Test call**: there is none in the protocol. The report is followed by a guide on both phones: call the Android phone's number from a third phone, answer on the iPhone, speak in both directions, and look
  at the report again.

## Test of a call's sound

The user's test of how R can be silent (`audio.md`), in a call whose sound I has: the call as it is (5 s†), each way for 6 s† with the call as it is between them, and, where it can be measured, the microphone. About 30 s.

- **SoundTestRequest** is answered with **SoundTestState**, at once; R says nothing by itself. I asks every second while its page shows a test that runs. START and STOP only by the user's touch. START that is not possible is answered with the state and `unavailable`.
- R plays nothing into the call and stores no sound: both people speak. What is wrong with a way ends its step at once. Everything is put back at the end, at STOP, with the call, and after a crash of R.
- WORKS says that the call goes on with it. Whether the phone is silent only a person can hear: I may ask, and tells with LISTENED. A way that somebody heard the call in is not used again.
- `confirmed`: the test changes nothing that is known of this model.

## Problem report

A text that each app makes of versions, models, states, the check-up, the connection's history, numbers about the sound of the last 3 calls, what is known about the silence, and kinds of errors. Its user sees it whole, and only its user shares it; no app sends it.

- No number of a person, name, message, code, network, address, key, file or place can be in it: it is written from kinds, states and numbers, and then every line must be one of a few forms with known words and numbers of at most five digits.
- **ProblemReportRequest**: I may ask for R's text to put it behind its own, for the user's touch. **R gives it only if its own user switched that on** (off by default); otherwise `allowed` is false and the text is empty. It is ASCII. I passes only lines of the known
  forms on, and shows them before they are shared. BUSY: one is being made.
