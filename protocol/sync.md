# SimBridge contacts and call log, version 1

Normative, with `transport.md`. R = Android (source of truth), I = iPhone. Android's log is written only by `rows.md`, and its contacts only by SaveContact, EditContact and StarContact.

## Call log

- **Pull**: on every new active session I sends CallLogSyncRequest with the newest `date_ms` it has minus 10 minutes, `limit` 100.
  R answers CallLogPage newest first (rows with equal dates are never split), `has_more` when older rows in the window remain; I
  then asks again with a larger `limit` (up to 1000 rows or 48 KiB). `since_date_ms` is inclusive. Because `date_ms` is a call's
  start, R also pushes rows it sent that were never acknowledged, on the next session (at most 200). I drops repeats by `id` and
  `date_ms`. Deleting a row: `rows.md`.
  On the first sync I asks with `since_date_ms` 0 for the newest 200.
- **Push**: after a call ends R sends a CallLogPage (with `in_reply_to` 0) holding the new row or rows, at the latest 5 s after the
  system wrote them, on the active session, if I sent a CallLogSyncRequest on that session: an I that does not know the call
  log never asks, would never ack, and would lose its GATT session over it (`transport.md`). I acks after storing. A row is identified by `id` **and** `date_ms`.
- Types follow the proto's names, not Android's numbers; unknown ones are TYPE_UNSPECIFIED. BLOCKED rows are sent but never notified. A row without a number has empty `address`.
- I shows missed calls (`MISSED`) in the list and as a notification when
  the row is newer than 24 hours and newer than the last time the app was open. Several at once are one notification.
- Without READ_CALL_LOG R answers PERMISSION_DENIED and I shows why, once.

## Contacts

- **Pull**: ContactsSyncRequest. Empty `since_token` is a full sync; otherwise R sends changes since then, tombstones included
  (`deleted`). The token is opaque and covers everything sent before it; I stores the token of the last page only after storing
  the page. R sends at most 60 contacts or 48 KiB per page (12 KiB on GATT), never a contact without a number. INVALID_ARGUMENT to a
  token means start over with an empty one; after that full sync I drops contacts that were not in it. Without a stored token
  I ignores unsolicited pages, and acks the others; an Error to one stops pushes to that iPhone until it asks again. I requests again on each new active session when it
  has no token or the last sync is older than 24 h; R sends an unsolicited ContactsPage for changes at most once per minute.
- `lookup_key` identifies a contact; it may change after an Android merge, then the old key arrives as a tombstone.
- Thumbnails at most 96 px, 6 KiB, JPEG; contacts with more are sent without one.
- `normalized` is E.164 when known, otherwise the plain digits; empty for `*`, `#` and SIP. With several exact matches the
  smallest lookup key wins. Alphanumeric senders match nobody.
- **Name of a caller or sender**: by exact `normalized` number; otherwise by the last 9 digits when exactly one contact matches. No
  match shows the number. Emergency and short codes (fewer than 7 digits) match exactly only.
- Needs READ_CONTACTS on Android, asked with a reason; without it everything else works and names are absent.
- **Privacy on the iPhone**: stored with file protection until first unlock, excluded from backup, never logged, never uploaded,
  not written to the iPhone's Contacts app, deleted on unpair and when the Android side unpairs.

## Saving a contact on Android

I sends **SaveContact**; R answers **ContactSaved** or Error, and later sends the contact like any other change (above). An R that
does not know it answers UNSUPPORTED.

- **New contact** (`lookup_key` empty): `display_name` 1 to 200 characters and 1 to 20 numbers of at most 64 characters, each with at
  least one digit; no control characters. R saves it where the phone saves new contacts (its default account, otherwise on the device).
- **Existing contact** (`lookup_key` set): the numbers that it does not have yet are added to it. Nothing is ever removed, renamed or
  overwritten. When all are there already, ContactSaved comes all the same. Unknown key: NOT_FOUND.
- `label`: `mobile`, `home`, `work`, `main`, `other` (any case) are Android's own kinds; empty means `mobile`; anything else is kept as a custom label.
- **Once only**: `client_id` is made by I for one wish of the user and kept until it has an answer. After a lost session I sends the same
  SaveContact again, at any time. R writes the id to disk before it writes the contact, so a repeat answers ContactSaved for the contact that
  is there and makes no second one; it is not compared with the first message. If that contact was deleted since: NOT_FOUND. R remembers
  the newest 500 ids of an iPhone, until it is unpaired. ContactSaved may carry a newer key than the first time.
- I does not send it on its own: only for what the user asked for, and one at a time.
- **Errors**: PERMISSION_DENIED without WRITE_CONTACTS (asked on the Android phone, with a reason; optional) or without READ_CONTACTS;
  INVALID_ARGUMENT for a broken rule; BUSY for more than 20 in a minute or 500 in 24 hours from one iPhone (a repeat of a finished one does
  not count); INTERNAL when Android refused. After BUSY, INTERNAL or no answer I may repeat it with the same id.
- Names, numbers and keys are not logged and not put in an Error's detail.

## Editing a contact on Android, and favourites

A Contact has `starred`, its e-mails, the kinds and ids of its numbers, and a `version`. An R that does not know them leaves them empty: then there is nothing to edit and I hides it. An I that learns of them for the first time asks for a full sync once.

- **EditContact** holds the name, all numbers and all e-mails as they should be; numbers and e-mails that came from R with their `id` and `label`. R compares them with what it has and writes **only the differences**:
  the same entry is not touched; one with a known `id` and another number or label is changed in place; one without an id is added; one that is missing is deleted. Everything else stays: the account, the picture, groups, addresses, notes, what other apps
  put there. A label that came from R and is unchanged keeps Android's kind, whatever that is; a changed one is as in SaveContact (for e-mails `home`, `work`, `mobile`, `other`; empty is `other`).
- Rules as in SaveContact: a name of 1 to 200 characters, 1 to 20 numbers; also at most 20 e-mails of at most 200 characters, each with an `@` and without spaces.
- What an account does not let be changed (a contact app's own entries, a SIM card) stays, also when it is missing in the request. A contact with nothing that can be changed has an empty `version`; EditContact is INVALID_ARGUMENT there.
- **Optimistic lock**: `version` must be the one of now, otherwise **CONFLICT** and nothing is written. It is made of what is shown (name, numbers, e-mails) and not of Android's counters, which change without a reason. I then asks for the changes
  (ContactsSyncRequest), shows both to the user and asks: keep the Android phone's, or send the user's with the new `version` and a new `client_id`.
- **Once only**: the `client_id` is kept as for SaveContact, in a memory of its own. A repeat of one that was written answers ContactSaved, whatever the version is now. If R's process died in between, a repeat that finds the wanted values there answers the same.
- Errors as for SaveContact, and NOT_FOUND for an unknown key.
- **StarContact** sets or clears Android's own favourite mark of the contact. Repeating it changes nothing. ContactSaved, or Error as above.

## Open

Dual-SIM rows carry `subscription_id`. Contact groups and voicemail are not in v1.
