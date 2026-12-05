# SimBridge mirrored notifications, version 1

Normative, with `transport.md`. R = Android, I = iPhone. Read-only: what chosen apps show as notifications on the Android phone, shown on the iPhone. Off by default, twice: the user switches it on in SimBridge on the Android phone, gives
Android's "notification access", and then picks **each app** there. No app is picked beforehand. Nothing of it can be switched on from I.

- **MirrorRequest** is answered with **MirrorState**: what the chosen apps show now. From then on R sends **MirrorChange** on the active session, **only if I sent MirrorRequest on that session** (until `stop`). No Ack: R stores nothing, and what is lost
  with a session comes with the MirrorState of the next. At most one MirrorChange a second; several changes of one key within it are one.
- MirrorState is at most 48 KiB, 12 KiB on GATT; the oldest are left out. MirrorChange is at most 12 KiB.
- **Never sent**: SimBridge's own, Android's own (`android`), ongoing ones and those of foreground services, group summaries, those of the categories call, transport (media), service, system, progress and navigation, those with the visibility
  SECRET, and those of a work profile or another user.
- **`hidden`** (no title, no text; app name and time only): when Android marks the notification as sensitive or has redacted it (Android 15 and later hide one-time codes from apps like SimBridge, and SimBridge does nothing to get around that), and, on every version, when
  the text looks like a one-time code. The user can allow codes for a single app on the Android phone; Android's own hiding stays.
- Text is plain text, cut to the limits. No pictures, no buttons, no replies, no removal on Android from I. `key` and `app_id` are hashes with a salt that is new for each start of R's process.
- **Icon**: FilePull with `app_id` gets one FileChunk: PNG, 64 px, at most 8 KiB. Only for an app of which a notification was sent in this session. I may keep it for the session.
- I shows them apart from SMS and calls, with the app's name, never as if they were the iPhone's own app; it keeps them in memory or, if the user wants that, in protected storage for at most 7 days, and deletes them when unpaired. An I in the background may make a notification of a
  MirrorChange. It tells its user that bank and messenger texts may be in it.
- I switches to its own settings per app (silent, off) itself.
- An R that does not know it answers UNSUPPORTED. R answers OFF without reading anything while it is off.
- **Privacy**: R keeps what is shown now in memory only, sends it only to an I that asked, and logs neither texts nor names of apps. Which apps were chosen is stored on R.
