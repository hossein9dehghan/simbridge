# SimBridge blocking, version 1

Normative, with `transport.md`, `calls.md`. R = Android, I = iPhone. Whom the user does not want to hear on the **iPhone**. It has nothing to do with the list of blocked numbers of Android itself: R neither reads nor changes that
one, and whoever is blocked there never reaches SimBridge.

- The list belongs to one I and lies on R, so that it works before the iPhone is woken. **BlockRequest** GET reads it, SET replaces it whole; both are answered with **BlockState**. SET with another `revision` than R's is answered with R's
  state, unchanged (I looks and asks its user). Each SET that changes something raises `revision` by 1.
- At most 500 rules, values at most 40 characters. NUMBER: at least 3 digits. PREFIX: `+` or a digit and at least 3 digits in all. SENDER: 1 to 11 characters, not only digits. WITHHELD: an empty value. INVALID_ARGUMENT otherwise, and for
  every NUMBER that is an emergency number and every PREFIX that one of 112, 911, 999, 000 or an emergency number of that phone begins with.
- **Matching** of calls: only digits and a leading `+` count. NUMBER: equal, or the last 9 digits are equal and both have at least 9. PREFIX: the number as given, or both with `00` written as `+`. Never matched: emergency numbers; calls that the
  network marks as emergency or that come in emergency callback mode; outgoing calls; a call that Android itself did not let ring.
- **After an emergency call** on the Android phone nothing is blocked for 48 hours (`paused_until_ms`), because it may be the callback. R remembers only the time.
- **A blocked call** is not told to that I at all: no CallState, and it is not in a CallSnapshot, until R's user answers it on the Android phone and after. I can therefore not answer it. If `reject_on_phone` is set, Android's screening
  role was given to SimBridge and the call is matched before it rings, Android rejects it: the caller hears what a rejected caller hears, and Android lists it as blocked. Otherwise the Android phone rings as always.
  Rejecting counts for the whole Android phone, also when other iPhones are paired; not telling counts for that I only.
- Sometimes R hears of a call a moment before its number, or cannot know whether the number is withheld; then it tells the call. So **I applies its list to every CallState as well** and does not ring for a match (it may show it silently).
- The call's row in the call log is sent as always. I makes no missed-call notification for a row that matches its rules.
- **Messages** (`messages`): R sends them as always; I puts a matching message aside without a notification. I uses the same matching; SENDER compares without case. It asks before it hides a thread in which the user has written.
- **BlockState** without `in_reply_to`: when the screening or the pause changes, on the active session, **only if I sent BlockRequest on that session**. No Ack.
- An R that does not know it answers UNSUPPORTED; I then says that only its own lists and notifications are filtered, which it can do alone.
- **Privacy**: the list is stored on R in private storage, is never logged, and is deleted with the pairing.
