# SimBridge with several devices on one phone, version 1

Normative, with `transport.md`, `calls.md`, `audio.md` and `rows.md`. R = the Android phone with the SIM. I = one paired device: an iPhone, an iPad or a second Android phone; "the others" are the other devices paired with
the same R. R already keeps everything per device (`transport.md`, "Session rules"): keys, sessions, the queue of messages, history. This is what they share, and who decides.

Everything here is new fields and new messages. An R that does not know them sends none and answers ElsewhereRequest with UNSUPPORTED; an I that does not know them ignores `owner` and never asks, and works as before.

## Who has a call

- **CallState.owner** says, to each device on its own sessions, which device has the call: OWNER_YOU, OWNER_OTHER, or OWNER_NONE (nobody: it rings, or it goes on on R itself). UNSPECIFIED is an R that does not know it.
  A change of owner is a change of the call: a new CallState with the next `sequence`, to every device. CallSnapshot carries it too. ENDED carries the owner the call had.
- **A device claims a call** when R accepts its AnswerCall, its PlaceCall (from the first CallState on), its MoveCall REMOTE ("Continue Here", also of a call that another device has), or HoldCall that takes a held call back. The claim is made before
  Android is asked, so it comes first: **when two answer at once**, the first AnswerCall that R takes has the call; R tells every device (the other one sees OWNER_OTHER while it still rings), and then answers the
  second AnswerCall with BUSY. If Android does not take it, the claim is taken back.
- **A device that sees OWNER_OTHER** for a call that it rings for or carries ends it in CallKit or Telecom as answered elsewhere, **without EndCall or RejectCall**, stops its sound, and keeps the call in its list, where it can
  be taken (MoveCall REMOTE). If the user had answered or talked there, it says so plainly ("Your other device has this call now"). A call that it learns of with OWNER_OTHER does not ring there.
- **A decline that crosses an answer**: a device whose user declined while another device answered sends nothing more for it: R refuses its RejectCall (INVALID_ARGUMENT, as for any call that is not ringing any more), and
  the device does not fall back to EndCall while the call is OWNER_OTHER.
- **MoveCall PHONE** and an answer on R itself (its notification, its own phone app) and every emergency call leave the call with no owner: OWNER_NONE, `on_phone` as in `calls.md`.

## What a device that does not have the call may do

| Request | From the owner | From another device | No owner |
|---|---|---|---|
| EndCall | yes | **yes**: hanging up is for every device ("End" on the card of a call that goes on elsewhere) | yes |
| RejectCall of a ringing call | – | refused (INVALID_ARGUMENT) once another device answered it | yes |
| AnswerCall | Ack, also again | BUSY | claims it |
| AnswerCall `hold_others` while another device has the call in progress | – | BUSY: its call is not put on hold from here | as `calls.md` |
| SetMuted, SendDtmf, HoldCall | yes | BUSY | as `calls.md` |
| MoveCall PHONE | yes | BUSY | Ack (nothing to do) |
| MoveCall REMOTE | Ack | **yes**: it takes the call | yes |

Mute is the owner's wish: when the call goes to another device, R ends that mute (the new owner's voice is heard), and the new owner starts unmuted.

## The sound and the silence of R

- Only the owner's START is taken for a call: R closes an audio connection that sends START for a call that another device has. When the owner changes, R ends the sound of the old owner's connection (the connection stays open
  for later calls) and the new owner's START takes it, as `audio.md` says for a new START.
- **R stays silent and dark** across a change of owner: the silence and the dark display belong to the call, not to a device (`audio.md`, "Silence of the Android phone"). They end when the call ends, goes to R itself, or no
  device has carried it for the times in `audio.md`; never because another device took it.

## What the others did (ElsewhereRequest, Elsewhere)

- I sends **ElsewhereRequest** on each new active session; R answers Ack. From then on R sends **Elsewhere** (without `in_reply_to`) on that session; it needs no Ack (`transport.md`: a push of a state). Nothing of it is
  kept on R: what is lost with a session comes with the history (`sync.md`) and the rows (`rows.md`).
- **`sent`**: another device sent a message (SendSms, also RejectCall's text and a scheduled one) and Android stored it: R reads that row and sends it to the others once, when it became SENT or FAILED. Never to the sender, which
  has its SmsStatus. I stores it like a message of the history (by `id` and `date_ms`), never as unread and never with a notification.
- **`read`**: another device sent MarkThreadRead (`rows.md`). R passes it on **before** it looks at its own switch, so this works also when R may not mark Android's messages read: then R still answers PERMISSION_DENIED
  and Android is not changed. I marks read what it has received in that conversation of R (`thread_id`) that is neither newer nor of a larger id than the bounds, and takes away their notifications and their part of the badge.
  A message that the user marked unread on that device stays unread. An I whose R answered ElsewhereRequest sends MarkThreadRead also while R's switch is off, so that the others hear of it; it takes PERMISSION_DENIED as done.
- Missed calls are not passed on: each device shows them from the call log (`sync.md`).

## Shared switches

- Controls (`controls.md`), internet sharing (`sharing.md`), the pause of blocking after an emergency call and the screening role (`blocking.md`), and R's own switches for reading and deleting (`rows.md`) are R's, one for all
  devices. **The latest request wins**: R does what it gets in the order it gets it, and nothing waits for another device. A SET or an ON/OFF is told at once to every other device that asked on its active session (the state with
  `working`, STARTING or STOPPING), not only when Android has done it; the usual gap of one second between two states of a session holds.
- A device's list of blocked numbers stays its own (`blocking.md`); only what it rejects on R counts for all.

## Not settled here

- Several Bluetooth connections at once, and the sound over L2CAP for one device beside the control messages of another, are limits of the phone's chip: only a real phone can tell (N-28, question 8).
