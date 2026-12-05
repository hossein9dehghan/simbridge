# SimBridge controls of the phone, version 1

Normative, with `transport.md` and `device.md` ("For all three" holds here too). R = Android, I = iPhone. I changes settings of the Android phone.

## Messages

- **ControlRequest** `GET` asks, `SET` changes one control. Both are answered with **ControlState** (`in_reply_to`), at once and whole: R never waits for Android before it answers. A SET that
  was begun is `working` in the answer; what became of it is in a later state.
- Later states come without `in_reply_to`, on the active session, **only if I asked on that session**, at most one a second, the last one never left out. They need no Ack: R does not wait for one
  and I sends none. Only the newest counts. The value of SCREEN and MEDIA and a countdown that runs on are no reason for a state of their own.
- An R that does not know it answers UNSUPPORTED; I then hides it. INVALID_ARGUMENT: an unknown action or control, or a value that the control does not have. BUSY: too often (below).
- Anything else that stands in the way is no Error: `refused` in the answer to a SET that was not begun, `failed` in the item of one that did not work.
- I asks (`GET`) on each new active session, and sends `SET` only for the user's touch or the user's own shortcut. It never repeats one after a lost session: it asks.

## Whether it is allowed

R's user has one switch, **off by default**, for all paired iPhones. While it is off, `allowed` is false and there are no items; a SET does nothing and is answered with the same. I then says where
to switch it on, which is no error. Switching it off ends nothing that was changed, but nothing more is changed.

## Values

- `value` is what R **read from Android**, never what was asked for. After a SET R reads it back before it calls it done; a value that stays another one within 3 s is FAILED. MEDIA cannot be read back,
  RESTART and REFRESH_NETWORK have no value.
- I may show what was asked for while the item is `working`; with `failed`, `refused`, an Error, or no word for 40 s it shows the read value again and says why.
- A control, reason or value that I does not know is not shown.
- NETWORK_MODE of a SIM is one of its `options`, which are the generations that the phone has and its carrier lets it use, or 0 where the user chose something else on the phone. R sets Android's setting of the user
  for that SIM to everything up to the chosen generation, and leaves everything else in it. There is an item for each slot; without a SIM, with fewer than two options, or without a way to read it, it is NOT_ON_THIS_PHONE.
- Values and units are in the proto. RING_VOLUME above 0 ends vibrate and silent, as on the phone.

## How

- What the app itself may do, it does: FLASHLIGHT, MEDIA, RING_VOLUME, SOUND_MODE. Everything else, and what Android refused the app, goes through the shell server: constant commands, with no text from I
  in them. Commands differ between Android's versions and makers: R tries its ways in order and begins with the one that worked last.
- Never: power off, unlocking, switching the screen on, installing, reading notifications, changing what Android asks its user for.
- **In a call** (ringing, dialled or going on, as the app or Android's audio says; also one of another app, and an emergency call): AIRPLANE_MODE, REFRESH_NETWORK, MOBILE_DATA, DATA_SIM, DATA_ROAMING, WIFI, LOCATION, NETWORK_MODE and
  RESTART are refused (IN_A_CALL), and a SET that waits is not begun any more. In an emergency call nothing goes through the shell server.

## Airplane mode

It means: the mobile radio off, the iPhone stays connected.

1. R notes what it changes (its own file, names of settings and their values only), then takes `bluetooth` and `wifi` out of `airplane_mode_radios` and reads that back. Not as it should be: put back, FAILED.
   Since Android 13 it also sets what makes Bluetooth and Wi-Fi stay on in airplane mode by the user's choice.
2. `cmd connectivity airplane-mode enable`, read back.
3. Bluetooth and Wi-Fi that were on and are not any more are switched on again.
4. The settings stay as R set them while airplane mode is on (Android 14 and later switch Bluetooth off when they change meanwhile), and are put back when it ends, whoever ended it, when the shell
   server starts again after its death, and when the user stops it, which ends airplane mode first. A setting that somebody changed meanwhile stays.

REFRESH_NETWORK is the same, and off again after 5 s.

## The safety net

Whatever can cut the link (AIRPLANE_MODE on, REFRESH_NETWORK, WIFI off, NETWORK_MODE) is taken back by R alone when no iPhone is there after it. The shell server holds it, so it survives the app.

- From the change on, the item has `undo_in_s`, at first 60. I answers such a state with a `GET`, again every 6 s while it is there, and after a lost session on the next one. A GET of any paired iPhone,
  at least **5 s** after the change, is the proof: `undo_in_s` is 0 then. (A session that only seems open proves nothing, and a session that came back does not either.)
- Without it, R undoes the change **60 s** after it, or after a phone call that goes on then; the item says UNDONE.
- It also holds when the shell server ended and started again, or the phone restarted: what was not proven by then is undone.
- The CPU is kept awake meanwhile.
- **NETWORK_MODE** has a second one: if the SIM had a network before, and finds none within **2 minutes**, or a call that goes on then, R sets the old mode again: NO_SERVICE. A network that it has 15 s after the change or later is the proof; while the radio is off
  nothing is judged. Several changes before they are proven are taken back together. A mode that somebody chose on the phone meanwhile, and another SIM in the slot, stay. After a restart of the phone the 2 minutes begin anew.
- WIFI off only from a SET that came over Bluetooth, and only while USB debugging is on, because the shell server would end with Wi-Fi otherwise, and the net with it.

## Restart

I asks twice, and says that after it the phone must be unlocked once on the phone itself before it is there again, and that the sound of calls may need the phone to join Wi-Fi once.

- SET with a `client_id`; R answers with `working`, waits 1.5 s and restarts. **Once only**: a SET with a `client_id` that R knows, also from before the restart, restarts nothing and is answered with the
  state. R keeps the last 10 ids and their times on disk. A missing or malformed id is INVALID_ARGUMENT.
- BUSY: more than 2 in an hour, over all iPhones.

## Limits

BUSY, for each iPhone: more than 30 SET in a minute, and more than 12 in 10 minutes of AIRPLANE_MODE on, REFRESH_NETWORK, MOBILE_DATA, DATA_SIM, DATA_ROAMING, NETWORK_MODE and WIFI off together. RING_VOLUME counts only for the first; I sends it when the
finger has left the slider. Switching airplane mode off or Wi-Fi on is never refused for the second.

## Privacy

The messages hold no names of networks or people and no identifiers of the phone; DATA_SIM is the subscription number that SimList has. R logs no values. "Last changed by the iPhone" in R's app is in memory only.
