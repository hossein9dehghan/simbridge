# SimBridge scheduled SMS, version 1

Normative, with `transport.md`. R = Android, I = iPhone. The Android phone sends an SMS at a time that was chosen on the iPhone, also when the iPhone is away then.

- **ScheduleSms** is checked like SendSms (the same limits and Errors) and additionally: `send_at_ms` is at most 60 s past and at most 366 days ahead (R's clock); `max_late_s` at most 86400. R writes it to disk **before** it answers
  with ScheduledList holding this one message.
- **Once only**: `client_message_id` is the id of SendSms and SmsStatus too. A repeat of a known id changes nothing and is answered with what is known of it. When the time comes R hands the message to the sending of SMS under that
  id, which sends an id once: so also a SendSms with it sends nothing more. From then on SmsStatus tells (`simbridge.proto`), also on later sessions.
- **After a restart** of the Android phone nothing runs until it is unlocked once. What is overdue then is sent if it is at most `max_late_s` late, otherwise MISSED and never sent. A changed clock or time zone: `send_at_ms` is a moment, not a
  time on the wall; I shows it in its own time zone.
- **ScheduledRequest** GET: everything that waits, and what ended within the last 7 days (without address and body). CANCEL: the state is CANCELLED, or what it is if it was not waiting; NOT_FOUND for an unknown id.
  To change a message I cancels it and schedules another id, after the CANCELLED.
- **Pushes**: ScheduledList, whole, on a change, on the active session and **only if I sent ScheduleSms or ScheduledRequest on that session**. No Ack. I asks with GET on each new active session.
- At most 50 wait for one I (BUSY), 100 ScheduleSms in 24 hours.
- `inexact`: Android gives SimBridge no exact alarms; then a message goes out when Android wakes it, usually within 15 minutes. `max_late_s` counts all the same, but never less than 1800 then.
- Each I sees and cancels only its own. Unpairing cancels what waits.
- **Privacy**: address and text are stored on the Android phone in SimBridge's private storage (not backed up, encrypted by Android until the first unlock) until the message is handed over or ended, and deleted then. This is the only text of a message that R stores.
- Addenda: what waits for one I is at most 40 KiB in all (BUSY), so that a list fits every transport. While the user has SimBridge's connection switched off on the Android phone nothing is sent; what falls due then is sent or MISSED as after a restart.
