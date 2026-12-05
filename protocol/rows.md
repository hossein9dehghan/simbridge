# SimBridge reading and deleting on both phones, version 1

Normative, with `transport.md`, `sync.md` and `mms.md`. R = Android (source of truth), I = iPhone. A **row** is one SMS, one MMS or one entry of the call log. It is named by its id **and** its date (RowRef): Android may use
the id of a deleted row again. R does all of this on the thread that reads contacts and the call log, so a ringing call never waits for it.

An R that does not know a request answers UNSUPPORTED; I then hides what it cannot do. An I that never asks gets nothing unasked.

## Whether it is allowed

- R's user has two switches, **off by default**, for all paired iPhones: one for messages (mark read and delete), one for the call log (delete). **PhoneAccessRequest** is answered with **PhoneAccess**; R sends a new one without `in_reply_to`
  on a change, on the active session, only if I asked on that session. No Ack.
- **Messages**: SimBridge is not the default messaging app, so Android ignores its writes in silence unless the app-op WRITE_SMS is allowed. The shell server allows it (a constant command, without text from I) when the user switches it on, or as soon as the server
  is there, and takes it back when the user switches it off. Until it is there the state is NOT_YET. Only the switch and the op together are ON.
- **Calls**: the runtime permission WRITE_CALL_LOG, asked for only when the user switches it on.
- **Contacts** (`sync.md`): `contacts` is WRITE_CONTACTS; it has no switch here.
- Without it: PERMISSION_DENIED, and nothing is changed. I then keeps its own read state and deletes on the iPhone only, and says so.
- **Never trusted**: R reads back after every write. What is still there, or still unread, is not reported as done: PERMISSION_DENIED when Android changed nothing at all.

## Read on the iPhone

- **MarkThreadRead**: sent when the user has seen the conversation (or chose "Mark as Read"), with the newest received SMS and the newest received MMS that I **has shown**, at least one of them. R marks received rows of that thread read whose date is not newer **and**
  whose id is not larger. So nothing that came later is ever marked, also when the thread number was given to another conversation meanwhile. Answered with Ack, also when nothing was unread. INVALID_ARGUMENT without a thread or a bound.
- I keeps the newest bound of each conversation until R answered, and sends it on the next session. After PERMISSION_DENIED it is dropped: read state is then the iPhone's own.
- R passes every MarkThreadRead on to the other paired devices that sent ElsewhereRequest, before it looks at its switch (`several.md`). An I whose R answered ElsewhereRequest therefore sends it also while the switch is off.

## Read or deleted on Android

R tells nothing about rows by itself. It says that there is something to ask about, and I asks about rows that it knows; so R needs no memory of them, and I learns of no row it did not have.

1. On each new active session, after an unsolicited RowsState, and about 2 s after new rows came (once for a burst; R tells of no change beyond the `through_id` it answered last), I sends **RowsRequest** for each kind with `through_id` and `stamp` of the last RowsState that it has **finished with** (0 and 0 the first time).
   R answers **RowsState**: `stamp` is made of the ids and dates of all its rows up to `through_id`, the largest id there is now; opaque. `same`: with I's `through_id` the stamp is the one that I sent, so nothing up to there was deleted.
2. If `same`, I sends **RowsCheck** for the rows that it has from R beyond its `through_id` (they may have gone before R was asked), if any. If not `same`, I sends **RowsCheck** for every row that it has from R, in parts of at most 400, oldest first. After the last part it keeps the RowsState of the beginning. An interrupted check is done again.
3. In either case: RowsCheck for received messages that are unread on I, if it has any.

- **RowsChecked**: `gone` are the places of rows that are not there any more: there is no such id, or it has another date. A sent message whose date moved by at most 10 minutes is the same one (some messaging apps date it again when it was sent). `read`: received and read.
- **I deletes nothing for an answer that is not whole**: `count` must be what was asked, places ascending and within it, `kind` the same. Otherwise the answer is not used and the check ends without being finished with.
- **Much at once** (more than 20 rows and more than half of what a whole check asked about) is deleted only if a second whole check, at least 60 s later, says the same of the same rows.
- An R whose store of that kind is empty answers BUSY for SMS and MMS: an empty store is more often a store that cannot be read. An R that may not read: PERMISSION_DENIED.
- Android's call log drops the oldest entries by itself (500 for each SIM). When R's log has 450 entries or more, an entry older than its oldest one is not `gone`.
- A row that is gone disappears on I, with its notification; it stays known there without its content, so that no repeat brings it back.
- What is read on Android is read on I: its count, its badge and its notification go. A message that the user marked unread on I stays unread. The opposite (unread again on Android) is not transmitted.
- **Unsolicited RowsState** (only `kind`): on the active session, only if I sent RowsRequest for that kind on it, when the rows up to the `through_id` that this session was told last are not the same any more, or other ones of them are unread. At most one
  every 5 s, the last one never left out. No Ack.

## Deleting from the iPhone

- Only for the user's confirmation, which says that it is deleted on **both** phones and cannot be undone. I deletes its own copy after R's answer, never before.
- **DeleteRows** with 1 to 100 rows. R looks at each row first: the id, the date (as for `gone`) and, for SMS and calls, the address (the last 7 digits, or the same text without case; both withheld). A row that is another one is left alone and named in `kept`.
  A row that is not there is done.
- **and_older**: a whole conversation (one request for its SMS, one for its MMS) or the whole call log. The one row in `rows` is the newest that I has; R looks at it as above, and that it is in `thread_id`. If it is not there or another one: NOT_FOUND, and nothing
  is deleted. Otherwise everything in the conversation that is neither newer nor of a larger id goes, also what I never loaded. Drafts and voicemail are never touched.
- **RowsDeleted** names by id what is still there after reading back (for and_older: the first 100). Nothing deleted although something should have been: PERMISSION_DENIED.
- **Once only**: R keeps the last 500 `client_id`s of an iPhone, on disk, until it is unpaired; written before the first row goes. A repeat of a known one skips the look at the newest row of `and_older` (it may have gone the first time); everything else is
  harmless to repeat, because a row is named by more than its id. After a lost session I sends the same request again; it never makes a new one by itself.
- MMS go with their parts.
- INVALID_ARGUMENT: no or too many rows, an unknown kind, `and_older` with another number of rows than one, or for messages without a thread. BUSY: more than 60 in a minute from one iPhone; a repeat does not count.

## Privacy

R stores the two switches and the `client_id`s. Ids, dates, addresses and what was deleted are not stored, not logged and not put in an Error's detail. I keeps ids and dates of what is gone, without content.
