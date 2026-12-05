# SimBridge call control, version 1

Normative, with `transport.md`. R = Android (owns the call), I = iPhone. Audio is separate (`audio.md`).

- R gives every call a `call_id` (random, 1 to 64 characters) that lives until ENDED. R is the only source of truth.
- **CallState** carries `sequence`, which R increases by 1 for every change of that call, starting at 1. R sends it on every open
  session. I ignores a CallState whose sequence is not larger than the last one it applied for that `call_id`.
- **CallSnapshot**: the live calls (not ENDED). R sends it before any CallState on every newly authenticated control session, also
  when empty.
  I ends every call it shows that is not in the snapshot, and applies the others like CallState. A call that another, faster
  session announced while this snapshot was on its way can be missing from it: a later state from that session, or from one opened
  after it, counts as news even with the same sequence. A call I gave up on its own is forgotten, so a later snapshot shows it again.
- **PlaceCall**: I sends its CallKit UUID as `client_call_id`. R answers Ack when Android accepted the request, or Error. The first
  CallState of that call carries the same `client_call_id`. R ignores a repeated `client_call_id` (within 10 minutes) and answers
  Ack. If no CallState follows within 10 s of the Ack, I ends its call as failed.
- **AnswerCall, RejectCall, EndCall, SetMuted, SendDtmf** are requests: Ack means Android accepted it, CallState tells what
  happened. They are safe to repeat. Errors: NOT_FOUND no such live call (after EndCall this means it is already over);
  PERMISSION_DENIED a permission or full call control is missing; BUSY another call is in the way (answering a second
  call without `hold_others`, placing one during a call); INVALID_ARGUMENT not possible in this state; INTERNAL Android is mid-change, try again.
- **RejectCall with `message`**: R rejects the call first and then sends the text to its caller, over the SIM that the call came on, exactly like SendSms with `client_message_id` (once only, SmsStatus, the same limits for the text). The Ack is about the
  rejection. If the call cannot be rejected, nothing is sent. The text is not sent, and SmsStatus says FAILED with `error_code` -1, to: callers without a number, alphanumeric or service numbers (fewer than 7 digits), emergency numbers, emergency
  calls and callbacks; to one caller more than once in 10 minutes, or more than 30 in 24 hours. A `message` without a valid `client_message_id`, or an id without a message: INVALID_ARGUMENT, and nothing is done. I sends it only for the user's touch, with
  a text that the user chose or wrote; nothing is sent by itself. **An R that does not know the fields** only rejects and never sends SmsStatus for the id: if none came within 10 s of the Ack, I sends SendSms with the same id and the address of the call (an R
  that does know sends nothing twice).
- A call that the user blocked for this iPhone is not told to it (`blocking.md`).
- **Several devices** (`several.md`): `CallState.owner` tells each device whether the call is its own (OWNER_YOU), another device's (OWNER_OTHER) or nobody's. The first device whose AnswerCall R takes has the call,
  the other is told before its own answer is refused (BUSY). Hanging up is for every device; mute, tones, holding and MoveCall PHONE only for the one that has the call; MoveCall REMOTE takes it from another device,
  which then ends it in CallKit as `answeredElsewhere`, without EndCall.
- Emergency numbers are refused with INVALID_ARGUMENT: they must be dialled on a phone itself. I refuses them too.
  `*` and `#` service codes (USSD, MMI) are refused the same way in PlaceCall; USSD has its own request (`device.md`).
- Numbers may be missing (withheld or no permission): `address` is empty and I shows "Unknown".
- A call that becomes ACTIVE without I having asked was answered on the Android phone: I ends its ringing with
  `answeredElsewhere` in CallKit. R keeps it live; `ANSWERED_ELSEWHERE` as an end reason is for other paired iPhones.
- Without full call control R cannot know when an outgoing call was answered: it stays DIALING, meaning "not known to be
  answered". I must not show it as failed or unanswered for that reason.
- Mute is not reported in CallState. R drops what I still sends of a muted call before it reaches the call. Beyond that it is
  phone-wide on Android: R also mutes the phone's own microphone, and undoes that when the call ends. While R itself keeps the
  phone's microphone silent (`audio.md`, "Silence of the Android phone"), SetMuted is about I's voice only: an unmute never opens
  that microphone. When the sound is no longer carried and the call goes on, a mute that I has not ended is phone-wide again (after
  2 s). Once R had to give in and is not silent in that call (`audio.md`), SetMuted does not touch the phone's microphone while the sound is carried. In
  these two cases R needs no full call control for it and answers Ack; nothing else changes for I.
- REMOTE on a call that never became ACTIVE means missed, like MISSED.
- I repeats an EndCall until ENDED or until it had no session for 60 s.
- The 10 s and 60 s limits are upper bounds: iOS may suspend the app in the background sooner, and the call then ends earlier
  on the iPhone only.
- If every session closes, I ends ringing calls after 10 s without a connection and keeps an active one for 60 s, showing
  that the connection is lost. R keeps calls untouched: losing the link never hangs up.
- Two calls at once: each has its own `call_id`. A second incoming call is shown and can be rejected. It is answered when no other call is there any more, or with `hold_others` ("Two calls").

## Two calls

Needs full call control. At most one call talks, one is on hold, and one rings; R never joins calls (no conference).

- `CallState.hold` says what can be done with each call in its state, and R sends a new CallState when that changes, also because of another call. **ACTIVE** and READY: it can be put on hold. **HOLDING** and READY: it can
  be taken back; the call that talks is put on hold for it, so this is also how two calls are swapped. **RINGING** and READY: the call in progress can be put on hold for it; a call that rings alone is NOT_NOW, which says nothing
  about answering. DIALING is always NOT_NOW. NOT_AVAILABLE: full call control is missing. UNSPECIFIED: an R that does not know holding, and ENDED. I shows no way to hold a call that is not READY.
- **HoldCall** `held`: an ACTIVE call is put on hold. Not `held`: a HOLDING call is taken back. A call that already is as asked: Ack. Any other state: INVALID_ARGUMENT. Not READY, or `held` while another call is on hold: BUSY. PERMISSION_DENIED without
  full call control, NOT_FOUND. Ack means that Android accepted it; CallState tells what happened. R gives Android a request that is repeated before it was done only once in 2 s.
- **AnswerCall with `hold_others`**: R lets Android put the call in progress on hold and answer. Only when it is READY, otherwise BUSY; PERMISSION_DENIED without full call control. Without another call it is an ordinary AnswerCall. An R that does not know the field answers BUSY.
  To end the one and answer the other, I sends EndCall, waits for ENDED, and then AnswerCall.
- **Which call comes back**: Android decides. It takes a held call back by itself when the user of either phone ends the one that talked; when the other party ended that, the held one stays on hold. I takes a call back only for the user's
  touch, or after a call of its own network during which iOS held it. R never does by itself.
- Never an emergency call, and no call while there is one (INVALID_ARGUMENT, `hold` NOT_NOW). Never a call with `on_phone`, and no call is put on hold for another one that way: whoever talks on the Android phone is not interrupted.
- **Sound**: R has one sound, that of the call that talks. I hears nothing of a held call and sends nothing to it (`audio.md`); SendDtmf to one is INVALID_ARGUMENT. SetMuted is each call's own: R makes the phone's mute follow the
  call that talks.
- **The silence and the dark display of R go on** from one call of I to another: a swap, a second call that I answers, and the end of one while the other is taken back are not the end of what I carries (`audio.md`).
- CallSnapshot has all of them, each with its `hold`.

## Going on with a call on the other phone

**MoveCall** (I to R, for a call that is DIALING, ACTIVE or HOLDING; RINGING is INVALID_ARGUMENT, an unknown call NOT_FOUND). Ack means that R did
what is below, not what the user hears. It is safe to repeat.

- **PHONE**: the user goes on on the Android phone. R sets `on_phone`, ends the call's audio connection (STOP), and with it the silence of the phone
  (`audio.md`); it ends a mute that I had set; with full call control it also takes the call off the loudspeaker, to the earpiece or a wired headset. A Bluetooth
  headset keeps it. Without full call control the route stays as it is. The call itself is never touched.
  After the Ack I stops its audio and ends the call in CallKit as `answeredElsewhere`, **without EndCall**. Without an Ack in 5 s I goes on with the call.
- While `on_phone` is set R closes every START for that call. SetMuted is then about the phone, as without sound (needs full call control).
- **REMOTE**: the user takes it (back) to this iPhone. R clears `on_phone` and I opens an audio connection. Only after the user's touch, in I's app.
- `on_phone` is part of CallState and CallSnapshot, so every I and every later session knows: I does not show such a call as its own in CallKit, also not when a
  snapshot brings it. It may offer to take it back. It is false again for every new call.
- **The user can also take the call on the Android phone** (R's notification): R does the same as for PHONE, without a request. An I that sees `on_phone` become true for a call it
  carries stops its audio and ends the call in CallKit as `answeredElsewhere`, without EndCall.
- **Emergency calls**: R sets `on_phone` on every call with an emergency number or that the network calls one, and on all other live calls while there is one. REMOTE is then
  INVALID_ARGUMENT. I never offers to take such a call.
- An R that does not know MoveCall answers UNSUPPORTED. Then I sends SetMuted false, ends its audio with STOP, remembers the `call_id` as not its own, and ends
  the call in CallKit the same way: R's phone takes the sound back when no audio connection is left (`audio.md`); only the loudspeaker stays as it was.
- An I that does not know `on_phone` sees an ordinary ACTIVE call; its START is closed.
