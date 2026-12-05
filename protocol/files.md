# SimBridge files, version 1

Normative, with `transport.md`. R = Android, I = iPhone. Photos and files between the two phones, in both directions, always started by a user and accepted by the other phone's user.

## How bytes travel

On the **control session**, and only when the receiver asks: **FilePull** asks for a piece, **FileChunk** is the answer. Nothing is ever sent unasked, so there is nothing to throttle and nothing that piles up in
front of a call: what is under way is at most what was asked for. A connection of its own was not chosen: it would need a third preface and channel keys in `crypto.md`, and would compete
with sound without either side seeing it.

| | TCP | GATT |
|---|---|---|
| `length` at most | 64 KiB | 4 KiB |
| FilePull without an answer, per direction | 2 | 1 |
| largest file | 1 GiB | 1 MiB |
| while a call lives on R (RINGING, DIALING, ACTIVE, HOLDING) | 1, of 16 KiB, and 100 ms between an answer and the next | none; the sender answers BUSY |

- A FilePull that breaks these is INVALID_ARGUMENT; BUSY means: again in 2 s or on another session. NOT_FOUND: the sender has no such transfer (any more). One wrong answer (another `offset`, more than asked, another `total`) ends the
  transfer as FAILED.
- The receiver asks on the active session. When TCP comes, it goes on there. While I has its messages on GATT by `Ping.use` and a TCP session is open on which the file was offered, files stay on TCP: I then sends FileOffer, FilePull and FilesRequest `end` on the TCP session, and FilesRequest on both, because what R says by itself comes on the active one. R answers on the session that it was asked on, with the limits of that one. A transfer above 1 MiB waits for TCP (WAITING_FOR_WIFI).
- **Resuming**: `offset` is where the receiver is. It keeps what it has (R: 24 h) and goes on from there after a lost session, or after its process died, because it asks by offset. I sends its FileOffer again on each
  new active session until the state is final; R answers with FileState (`received`) and pulls on. R never pulls a file that I did not offer **on that session**.
- **Whole**: at the end the receiver compares the SHA-256 of the file with `sha256` of the offer. Different: FAILED, DAMAGED, and everything received is deleted. Only a checked file is stored where the user sees it.
- A transfer that moved nothing for 24 h is EXPIRED. An offer that the user did not answer within 10 minutes is EXPIRED too (I may offer it again under another id, for the user's touch).

## I to R

1. I sends **FileOffer**. R answers **FileState**: ASKING, or at once RUNNING or WAITING_FOR_WIFI when the user of the Android phone switched on "accept without asking" (off by default), or what it is already.
2. R asks its user in a notification (nothing about the file on the lock screen) and in its app. REFUSED, or it pulls.
3. R sends FileState (`in_reply_to` 0) on each change of state and at most once a second for `received`, **only on a session on which I offered that file or sent FilesRequest**. It needs no Ack.
4. DONE: checked and stored in Downloads/SimBridge. Android gives a second file of the same name a number.

Refused with FileState FAILED: TOO_LARGE, NO_SPACE (R keeps 200 MiB free beyond twice the file), TOO_MANY (more than 20 that are not over, or more than 200 in 24 hours from one I). INVALID_ARGUMENT: a broken field.
R takes nothing of `name` but its last path component: control characters, `/ \ : * ? " < > |` become `_`, leading dots go, and it is cut to 120 characters. `content_type` decides nothing but Android's icon.
Nothing is opened, installed or unpacked.

## R to I

1. The user shares files to SimBridge on the Android phone and picks the iPhone. R copies them into its private storage (the sharing app's permission ends with the screen) and hashes them.
2. R sends **FileOffer** on the active session, **only if I sent FilesRequest on that session**; it needs no Ack. I asks with FilesRequest on each new active session and gets every offer that is not over in FileList.
3. I shows it (a notification when in the background) and asks its user; then it pulls. While it waits for its user nothing is sent.
4. I ends it with FilesRequest `end`: DONE, REFUSED, CANCELLED, FAILED or EXPIRED. R then deletes its copy. Without that R deletes it after 24 h (EXPIRED), and with the pairing.
5. A FileState of R (`in_reply_to` 0) with CANCELLED: its user took it back. I deletes what it has.

At most 20 files and 1 GiB wait on R for one I.

## Ending

Either side ends a transfer in either direction at any time: I with FilesRequest `end` (CANCELLED), R with FileState CANCELLED. The answer is FileList. A final state never changes again, and R remembers it for an hour.
Unpairing ends everything and deletes what is not stored yet.

## Other sources of FilePull

`mms_part_id` (`mms.md`) and `app_id` (`notifications.md`) are asked for in the same way and with the same limits, without an offer, and only by I.

## Compatibility

An R that does not know FileOffer or FilesRequest answers UNSUPPORTED: I hides the feature. An I that never sends FilesRequest or FileOffer gets no message of this kind. I answers FilePull for a transfer it does not know with NOT_FOUND.

## Privacy

Files go only over the encrypted session between the two phones. Not logged: names, types, sizes of single files. R stores until the end: the part that it received or its own copy, and the offer (name, type, size, hash).
