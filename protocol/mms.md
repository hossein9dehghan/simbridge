# SimBridge MMS, version 1

Normative, with `transport.md` and `files.md`. R = Android, I = iPhone. **Receiving only**: R reads what the messaging app of the Android phone has stored.
Sending is out of scope: Android lets only the default messaging app store and send MMS properly, and SimBridge is not that. I offers no reply to a
group and no picture in a reply; a text to one person of it is an ordinary SendSms and I says so. RCS is not readable by apps and is not in here.

- **Pull**: on every new active session I sends MmsSyncRequest with `since_date_ms` = the newest date it has minus 10 minutes (0 with `limit` 100 the first time). R answers
  MmsPage, newest first; messages of one date are never split. `has_more`: older ones in the window remain; I goes on with `before_date_ms` = the oldest date it got.
- **Push**: R sends MmsPage (`in_reply_to` 0) with new received messages on the active session, **only if I sent MmsSyncRequest on that session**. It needs an Ack, after storing; unconfirmed ones go
  out again on the next such session. A row is identified by `id` **and** `date_ms`.
- A message whose content the phone has not fetched is `not_downloaded`; it comes in pulls only. When the phone fetches it, Android gives it **another id**, which is pushed; I then drops the
  `not_downloaded` one of the same `thread_id` whose date is at most 10 minutes older. R never makes the phone fetch anything.
- R waits until the parts of a new message are there, at most 10 s.
- **Size**: at most 12 KiB a page on GATT, 48 KiB on TCP; a single message that is larger comes without `text` (`text_cut`) and with its first 10 parts. No pictures in pages.
- **Thumbnail**: FilePull with `mms_part_id` and `thumbnail` gets one FileChunk: JPEG, at most 240 px and 12 KiB. For every transport; one at a time on GATT.
- **Original**: FilePull with `mms_part_id` as in `files.md`. Over TCP up to 10 MiB; on GATT only parts up to 300 KiB, others are BUSY there: I shows "on Wi-Fi". The type is the sender's claim: I
  decodes pictures with the system's decoder, shows other types as files, and opens nothing by itself.
- `from` and `to`: numbers as stored, like SmsMessage.address. R leaves out its own number where it knows it (the SIM's, and Android's own placeholder). `group` = more than one other person takes part.
- Deleting and reading: `rows.md`. FilePull of a deleted one is NOT_FOUND.
- Without READ_SMS: PERMISSION_DENIED.
- **Privacy**: as for SMS. R stores the last confirmed row id of each I and nothing else; thumbnails are made on request and not kept. Nothing is logged.
