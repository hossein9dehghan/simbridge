# SimBridge call audio, version 1

Codec `0x00` is TCP only and `0x01` L2CAP only. Builds on `crypto.md` (audio channel keys, record type `0x20`) and `transport.md` (audio connections).
Values marked † are starting points to be tuned by measurement on real phones.

## Connection

I opens an audio connection when the user answers or places a call: TCP when the active control session is IP, otherwise
L2CAP on the PSM from INFO. Both directions use record type `0x20`; its plaintext starts with a kind byte.

| Kind | Plaintext | Meaning |
|---|---|---|
| `0x01` START | kind, codec (1), call_id (UTF-8, 1 to 64 bytes) | I sends it first with the codec it wants. R answers with the same START, or closes when that call is not active or the codec is not offered |
| `0x02` MEDIA | kind, index (4, BE), one frame of the codec | one 20 ms frame; index counts 20 ms steps of media time from 0, per direction |
| `0x03` STOP | kind | sender is done; the connection closes after it |
| `0x04` JOIN, `0x05` FLOW, `0x06` REPORT | | see "Two ways"; only between an R that says it knows them and an I that uses them |

DIALING counts as active (ringback). START while RINGING waits up to 10 s for ACTIVE. On HOLDING no MEDIA flows but the
connection stays; START on a held call, or while R has no call audio, closes. A newer START takes the sound and
the older one gets STOP. So with two calls (`calls.md`) the sound follows the one that talks: I ends the connection of a call that was put on hold for another one, and opens one
for the other as soon as that is ACTIVE.

Any other kind, a MEDIA before both STARTs, an index that does not increase, or a wrong length closes the connection.
For Opus, a packet of a valid length that is not a 20 ms frame is concealed, not a reason to close. A gap in index means the
sender dropped frames. Audio connections have no idle timeout; they end with the call or the control sessions. While muted, I sends no MEDIA and continues the index by elapsed time.

## Two ways

The sound of a call may run over TCP and L2CAP at the same time for a while, so that it can go from one to the other without a hole (make before break). R says that it knows this
with bit 0 of `Pong.features` (`transport.md`). Without that I uses none of it, and everything is as above. An I that never sends JOIN or FLOW gets nothing of it either.

| Kind | Plaintext | Meaning |
|---|---|---|
| `0x04` JOIN | kind, codec (1), call_id (as START) | I sends it first, in place of START, on a second connection of the same `S_I`, on the other transport, while its sound of that call is open. R answers with the same JOIN, or closes this connection; the first one is not touched |
| `0x05` FLOW | kind, 0 or 1 | I to R: whether R sends MEDIA on this connection. After START it does, after JOIN it does not |
| `0x06` REPORT | kind, last index (4, BE; `0xffffffff` before the first MEDIA), received (4), late (4) | R to I, every 500 ms† on a connection that flows and where I sent a FLOW: what came there since it opened. Late: after its turn, whether or not the other connection had it in time. The counters are modulo 2^32 |

- **One numbering**: the index is of the sound, not of the connection: the same index on both connections is the same 20 ms. On each connection it still increases.
- MEDIA of I is welcome on every open connection, whether or not that one flows for R. I sends on a connection exactly while it asked R to.
- **The receiver takes the first copy of each index** and plays nothing twice. Each connection has its own decoder, which gets every copy that is in time, also the ones that are not played; a change of connection
  is faded over 10 ms†. While both bring frames (one within 300 ms†), and the slower one brings some after their turn, the receiver waits one frame longer (concealed), at most every 100 ms† and within the limits of its buffer, until the
  slower one is in time too. What is more than 250 ms behind is not waited for and teaches the buffer nothing.
- **A connection that begins to flow gets the last 8 frames† first** (160 ms), as far as they were not sent there: the other one may have lost them. Only then may 8 wait instead of 5.
- **A connection that ends leaves the other one**: the sound goes on there without a new port, and the index too. STOP of I ends that connection only; STOP of R ends the sound. When the only
  connection that flowed is lost, R lets every other one flow at once, without being asked; I then does the same (MEDIA on a connection that was not asked for, except in the first second after FLOW 0).
- Muted, on hold, and the end of a call: as above, on every connection. A newer START ends all of them.
- One audio connection on each transport (`transport.md`): a newer one on the same transport replaces the older one before JOIN is even read.

How I chooses (a local rule, not part of the protocol; `WayMeter` and `WayChooser`): the second connection is opened 2 s† after the sound began and waits without MEDIA. When the one that is used stalls (160 ms† nothing, or 180 ms† of sound
without an acknowledgement), or its quality falls, both flow. The first one stops when it was bad for 400 ms†, the second one has brought 12 frames† in a row in time, R reports nothing late there, and it is clearly better;
otherwise help ends after 2 good seconds†. It goes back to Wi-Fi when that was strong for 10 s†, doubled up to 80 s† each time that was a mistake. Both bad: both flow, and I's buffer may hold 400 ms†.

## Codec

Codec `0x00`: PCM, 16 kHz mono signed 16 bit little-endian, 640 bytes per frame. Only over TCP; it is the first path to get
sound end to end and stays as a fallback and for tests. On TCP I starts with `0x00`; on L2CAP it must be `0x01`, because raw PCM (256 kbit/s each way) does not fit BLE. Both sides
may support `0x01` on TCP too, but v1 uses it only over BLE. libopus (BSD) is compiled in on both sides from a recorded release
and hash; frames are raw Opus packets without any container.

Codec `0x01`: Opus, 1 to 1275 bytes per frame:

Opus (libopus on both sides), 16 kHz mono, 20 ms, VOIP application, 24 kbit/s† constrained VBR, no FEC and no DTX in v1
(the transports are reliable, so loss shows up as delay, not as missing packets).

## Delay rules

- A sender never blocks on the network. It keeps at most 5 frames† queued and drops the oldest.
- The receiver uses an adaptive jitter buffer, late frames dropped, gaps concealed by Opus PLC. I: 100 ms† at the start, between 60 and 250 ms†, because
  the test phone delivers captured sound in bursts of three frames, 60 ms apart. R: 60 ms† at the start, between 40 and 250 ms† (since 2026-11-24), because I sends an even stream; a frame that
  comes late raises the target by 20 ms, 10 s† without one lower it.
  If it holds more than its target for 2 s†, it drops a frame to catch up; R, when it holds 40 ms† or more too much for 0.5 s†, drops all of what was too much at once.
- R has a gain for each direction between the codec and the call (0 dB; other values only for trying in debug builds): a plain factor, above -4 dBFS a soft limiter
  without memory, so it adds no delay. What I sends and gets is not a matter of this protocol beyond that.
- Target mouth to ear on the link: under 200 ms. Measure it, do not assume it.

## Android side

- The shell server only moves PCM (16 kHz mono 16 bit, 20 ms) over its private socket. Opus, crypto and network stay in the
  app, so the shell process holds no keys and needs no native code.
- The server starts capture or injection only on the authenticated app's request, only while the phone is in a call, and stops
  when the call ends, the app session closes, or no frame request came for 2 s. No sound is written to disk or logged
  (debug builds log counts and times).
- Capture: `VOICE_DOWNLINK`. Injection order: API 33 uplink track, `TYPE_TELEPHONY`, `USAGE_CALL_ASSISTANT`.

## Silence of the Android phone

While R carries a call's sound, R may silence the phone's own microphone and earpiece (a setting, on by default), by whatever method
was confirmed on that model. On other models R finds one out ("Phones that nobody has tried"); until then nothing is silenced.

- Only while both directions run and injection works, inside a call: nobody is muted who could then not be heard at all. Where injection has worked on this phone and Android version before, the silence begins with I's own
  wish (PlaceCall, AnswerCall, MoveCall REMOTE), before Android dials or answers (since 2026-11-24). It ends by itself when the call is not there after 10 s, when no sound runs 20 s after the wish or 8 s after the call
  became active, 10 s after its sound ended, when I has no session for 10 s and no sound, when the call is held, taken on R or an emergency, or when injection does not open.
  With two calls of I it goes on while one of them talks, and for 5 s after none does: a swap does not open the phone's microphone or earpiece in between (since 2026-11-25). A call that was answered on R is not silenced by this.
  With several devices it belongs to the call, not to a device: a call that another device takes (MoveCall REMOTE, `several.md`) stays silent and dark in between, and the times above count for the new device (since 2026-11-26).
- Everything is put back when the sound, the call, the app's session or the shell server ends, also by SIGKILL (a second process holds
  the original values) and, from a file, after both died or the phone restarted. A value that somebody changed since is left alone.
- Speaker, route, volume or mute on the phone do not end it (since 2026-11-24): what was silenced and is changed is silenced again at once. Only when that happens more
  than 10 times in 10 s (counted at most twice a second, so that a held volume key is not a fight at once) R gives in: the rest is put back, and nothing is silenced again in that call.
- Besides the mute, R holds the call volume of every device (earpiece, speaker, wired, USB) at its lowest, because a new route is played at that device's volume for a moment whatever the mute
  says. The volumes first, the device in use before the others, then the mutes, because setting a volume ends the mute: after the mutes no volume is set, except in the moment in which the mute is made again. At the end volumes while still mute. What a phone refuses is not waited for, and not tried again. A volume that the user changed to something else meanwhile is left alone at the end. Bluetooth headsets keep theirs.
- A phone may send the call's volume to its hardware again without any sign, and forget the mute that it still claims (the test phone). The mute is made again at every change of the call, the audio mode and the route, 0.3 and 1 s after it, every 2 s while
  the volume in use is at its lowest, and at once when the captured sound, which comes after that volume there, is suddenly loud.
- Because of that R brings the captured voice to one loudness before it is encoded (peaks of about -6 dBFS, at most 42 dB). For I nothing changes.
- Taking the call back is explicit: "Continue on this phone" in R's notification or MoveCall PHONE (`calls.md`) end the sound on I as well; switching the setting off in R's app ends the silence only.
  While a call is carried and silenced R shows that notification, also on its lock screen, with why the phone is silent and without names or numbers.
- An emergency call, or one that the network calls one, is never carried and never silenced, and while there is one no other call is. The shell server looks itself, too.
- R may start what is needed for it as soon as a call rings or is dialled and I has a session; nothing is changed before I's wish.
- For I nothing changes; `calls.md` says what SetMuted means meanwhile.

## Phones that nobody has tried

A local rule of R (since 2026-11-25; not seen on any phone yet, the test phone needs none of it). Nothing here applies to a confirmed model, an emergency call or a call of another app.

- **What is tried**, one after the other: the headset that does not exist (only where the phone's audio policy has an output for a Bluetooth headset and no real headset is connected), then muting with the lowest volumes, then nothing. The
  maker decides the order only where the policy does not say. The microphone: with the headset it is not the phone's; with muting it stays on, unless it was measured that a muted one lets I's voice through.
- **First the call as it is**: at least 1 s† and 0.5 s† of frames with something in them in both directions. A call in which nothing is heard is not touched.
- **Then the method is watched**: frames come (1 s† without one is the end of it), they are not zeros for longer than the call was before (1.5 to 6 s†), the voice is taken by its track (1 s†) and that track still leads to the call, the phone does not
  undo it (3 times in 4 s†). Otherwise it is undone at once, which leaves both phones playing. Only when the sound is back within 2.5 s† without the method was it the method's fault; otherwise it is a doubt, and four of these are one fault. After 4 s†
  with sound in both directions it works, and later calls are silent from I's wish on.
- **Changes** are free in the first 10 s† of the sound; after that there is one more, then nothing is silenced in that call. A method that worked needs two bad calls to be given up; one that the phone undoes, or in which R's process ended, two as well.
- **The microphone with muting**: if `VOICE_UPLINK` can be captured without disturbing the call, its levels are compared with those of the injected voice; only if that voice is found there, the microphone is muted and the same is looked for again.
- **After the call** (3 s†): the phone would ring with its loudspeaker, and what is played moves on. If not, twice, everything is taken away once more with more patience, up to three times, and the method is never used on that phone again.
- **Kept**: words about each method, for this phone and this build of its system, in the shell server's own file; forgotten after a system update or by the user. Numbers about the sound are only compared, sound is neither stored nor sent.
- If nothing is left to try, R says so in its check-up (`device.md`).

## Display of the Android phone

What was dark before a call that I makes, answers or fetches stays dark in it, as with a headset (since 2026-11-25; a setting, on by default; needs the shell server). Nothing of this is part of the protocol.

- Dark before: the display was off at I's wish (PlaceCall, MoveCall REMOTE), or before the call rang that I answers. It may have come on up to 1.5 s before Android tells us that it rings.
- After each change of that call (the wish, dialling, active, its end) the display may come on for 2.5 s because of it, and goes off again 200 ms later, once for each change, with the sleep key (not the power key, which can end a call).
- At any other time it is the user: nothing more is done in that call. Also after unlocking, after "Continue on this phone", on hold (but not between two calls of I), without I's sound 8 s after the call became active, and while another app has a call.
- When another call rings: nothing more, unless I answers that one too; then it counts like the first, with the display as it was before it rang.
- Never in an emergency call (the shell server looks itself), never while a call rings that nobody has answered. Touches and keys are not known: no app may see them, and R does not read the input devices for it.

## Must be proven before relying on it (the test phone first)

1. Real speech in both directions at once, 10 minutes (P0A-02, P0A-03).
2. `VOICE_DOWNLINK` contains only the other party: on 2026-11-21 `VOICE_UPLINK` had signal too, unexplained.
3. The phone's own microphone can be silenced while injection still reaches the call. Otherwise the room around the Android
   phone is heard by the other party.
4. The phone's earpiece can be silenced while downlink capture still works.
5. Injected speech does not come back through `VOICE_DOWNLINK`.
6. How long audio stops when adbd restarts (8.7 s today, mostly a fixed wait).
