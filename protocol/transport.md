# SimBridge transports, version 1

Normative, together with `crypto.md`. I = iPhone (initiator, BLE central), R = Android (responder, BLE peripheral).
A **message** is one handshake message or one record from `crypto.md`. Nothing here is trusted: authentication comes
only from the handshake. Any violation below closes the connection without detail.

## Limits

| | Value |
|---|---|
| Largest message before the handshake is complete | 1024 bytes |
| Largest message afterwards | 64 KiB on GATT, 1 MiB on streams |
| Handshake must complete within | 10 s of connecting |
| Unauthenticated connections R keeps open (all transports together) | 3; further ones are closed at once |
| Each side sends Ping on an idle **TCP** control session every | 15 s |
| Either side closes a **TCP** control session when nothing valid was received for | 45 s |
| GATT control sessions are never closed for silence; see "Sleeping phones" | |
| R disconnects a GATT session when a message it sent needs an Ack and has none after | 20 s |
| I, on coming to the foreground, pings the GATT session and drops it when no Pong came within | 5 s |
| R closes TCP when sent data stays unacknowledged (`TCP_USER_TIMEOUT`) for | 5 s |

## BLE

| | UUID | Properties |
|---|---|---|
| Service (advertised; the only identifying data in the advertisement) | `DB199043-95B1-4520-A3F4-E9A7EAFC90E2` | |
| INFO | `65B3ABD4-74AA-4AB0-9AFF-1A6279BF132A` | read: `version=0x01 (1) \|\| audio PSM (2, BE, 0 = none)` |
| RX (I to R) | `12E4B6BC-7F9D-450E-A2CE-FC325BCC2409` | write with response |
| TX (R to I) | `193FCBEA-68DA-472A-BAF9-CB0051DAFA27` | notify |

- No BLE bonding is required or used, also when the user has paired the phones in their settings (`sharing.md`, "Bluetooth"); our own crypto protects every byte. R uses `listenUsingInsecureL2capChannel`.
- The advertisement and INFO carry no name, device id or key. I finds its phone by running the handshake.
- Order: I connects, discovers, reads INFO, enables notifications on TX, then sends ClientHello on RX.
- R keeps separate state per central and drops it on disconnect. It sends the next notification only after
  `onNotificationSent`.

### GATT fragmentation

```
fragment = header (1) || [total length (4, BE), first fragment only] || payload
header   = FIRST 0x80 | LAST 0x40 | seq (6 bits)
```

`seq` starts at 0 per direction when the connection opens, and increases by 1 modulo 64 for every fragment, also across
messages. A fragment is at most `limit` bytes including its header, where `limit` = min(ATT MTU - 3, 512), at least 20. For I to R
this is also the limit although RX uses write with response: long (prepared) writes are not allowed and R refuses them.
(CoreBluetooth: use `maximumWriteValueLength(for: .withoutResponse)`, not `.withResponse`.)
A sender fills all fragments except the last; a receiver does not check that. One message at a time per direction; messages are never interleaved.
The receiver rejects: a wrong seq, FIRST inside a message, a continuation without FIRST, an empty payload, a total length
of 0 or above the limit, more bytes than the total, and LAST that does not complete the total exactly (or is missing when it does).

## Streams (TCP and L2CAP)

I opens the connection and sends one preface byte: `0x43` = control, `0x41` = audio. Then both sides use the 4-byte
length framing of `crypto.md` for handshake messages and records. A zero length is rejected. Every connection runs its own full handshake.
An audio connection must use resume mode, and R accepts it only while the same `S_I` has an authenticated control session.
The preface is not authenticated; a changed preface only makes the record type or key checks fail.
Pair mode is allowed on GATT and on TCP control connections.

## Wi-Fi discovery

R registers `_simbridge._tcp` with a random instance name (16 hex digits, new for each registration) and TXT
`v=1`, `n=<nonce>`, `t=<tag>`, where nonce is 8 random bytes, new for each registration, and

```
tag = first 8 bytes of HMAC-SHA256(key = device_id, "SimBridge-v1 mdns" || nonce)
```

`n` and `t` are base64url without padding. `device_id` is known only from the pairing QR, so others cannot link
registrations. The tag is only a filter: a match still runs the full handshake.

## Session rules

- R keeps at most one authenticated control session per `S_I` **and transport kind** (BLE: GATT; IP: TCP). A newer session
  replaces only the older one of the same kind, and only after its ClientFinished verified. BLE and IP may be open together.
- The **active** session is IP when one is authenticated, otherwise BLE, unless I chose (`Ping.use`, below). Each side sends unsolicited messages only on the
  active session, except that R sends CallState on every open session; see `calls.md`.
  A reply always goes on the session its request came from.
- The two sides may switch at slightly different moments, so each accepts unsolicited messages on either session and
  acknowledges them on the session they came on.
- When any session closes, R resends the SmsReceived and SmsStatus it sent there and that are not acknowledged, on the session
  that is active then.
- On every new active session R sends a full SimList and DeviceStatus.
- Likewise MmsPage (`mms.md`). Every other kind of push has no Ack, and goes only to an I that asked for it on that session; each spec says so. Elsewhere (`several.md`) is one of them.
- `request_id` 0 is answered with INVALID_ARGUMENT, except in replies that set `in_reply_to`. An Error in reply to a push
  counts as handled: it is not resent. An Error is never answered with an Error; INVALID_ARGUMENT for `request_id` 0 has
  `in_reply_to` 0. Late or duplicate replies are ignored. A valid record that is not an Envelope closes the session.
- Unpair: either side sends `Unpair` when it can and deletes the peer's key at once; the receiver deletes its own copy and
  closes every session of that peer. Without a connection only the local key is deleted.
- The audio PSM comes from INFO; `AudioChannelInfo.l2cap_psm` is informational.
  I acknowledges both, only after storing them, and drops a repeated SmsReceived by `SmsMessage.id` and `date_ms`
  (Android may reuse the id of a deleted message), and a repeated SmsStatus by its content.
- Control is GATT on BLE. L2CAP carries audio only; R closes an L2CAP connection with the control preface.
- An audio connection needs an authenticated control session of the same `S_I` of either kind. It survives a replacement
  and closes when the last control session of that `S_I` closes. R keeps at most one audio connection
  per `S_I` **and transport kind** (TCP, L2CAP); a newer authenticated one replaces the older one of the same kind. (Until 2026-11-24 one per `S_I`: an I must not
  open a second one at an R without bit 0 of `Pong.features`.)
- `Pong.features` (R, in every Pong; 0 from an older R): bit 0, sound on two ways (`audio.md`); bit 1, `Ping.use`. I gets a Pong right after each handshake, because it sends a Ping then.
- **Ping.use** (I to R, only when bit 1 is known): the session it comes on is the active one from now on, until I sends it on another one or that session ends; then the rule
  above holds again. I uses it when the rule would choose the worse one (a Wi-Fi that is open but slow), and to take that back. Nothing is closed; what was sent and not acknowledged on the other session stays
  there and is sent again when that closes, as always. Replies go where their request came from, as always.
- Only valid records reset the 45 s timer. On GATT the 10 s handshake timer starts at the central's first access to our
  service, because R sees every LE connection of the phone.
- A pair-mode handshake that reached ServerFinished and then fails, times out or disconnects counts as one of the 5 failures.
- Replies carry their own `request_id` and set `in_reply_to`.
- I prefers TCP when the phone is found on Wi-Fi. A live audio connection stays on its transport; the sound moves by a second one (`audio.md`, "Two ways"), or, with an R that does not know that,
  by a new one after the old one broke. The call itself is untouched.

## Sleeping phones

Both phones sleep: Android stops its CPU and with it every ordinary timer, and iOS suspends the app. So on BLE nothing may depend
on a timer that has to fire while a phone sleeps, and a deadline that passed during sleep must not close anything by itself.

- Loss of the BLE connection is detected by the link layer (supervision timeout), not by silence.
- **I, on a lost or failed BLE connection**: in the same callback, without any delay or backoff, requests a pending connection to
  every known peripheral **and** a scan for the service UUID, and leaves both open. iOS keeps them while the app is suspended and
  wakes it. The address of the Android phone changes about every 15 minutes, so the pending connection alone is not enough.
  Backoff applies only after a failed handshake, only in the foreground; in the background the next attempt is again a pending
  connection or scan result.
- I treats time spent suspended as no time at all for every deadline of a BLE session, and after being woken first handles
  what arrived.
- **R** keeps advertising at all times while the link is on, also while connected, and restarts it after every connect,
  disconnect and Bluetooth restart. For work triggered by an SMS, a call or a GATT request it holds a partial wake lock for at
  most 30 s, never permanently. It asks the user once, with a reason, to exempt it from battery optimisation.
- After a reconnect R sends what is unacknowledged at once, calls first.
- **A closed session must never be left on an open link.** On Android `cancelConnection` of the GATT server does not reliably
  drop an iPhone. When R ends a GATT session for any reason while the link is up, it first notifies one fragment of the single
  byte `0x00` (reset; a central that does not know it rejects it as malformed, with the same effect), then cancels the
  connection; if the link is still up 5 s later (awake time) it closes and reopens its GATT server. I, on a reset, on a write error,
  or on any session error, cancels the connection itself and connects again at once, also in the background.
- **A link can outlive R's process**, and with it the GATT server and every session; I then still believes in its session. When R's
  GATT server opened, R notifies the reset once to every central that was connected before it and has not used the service since (the
  subscription of the old server is not needed for that; whoever is not I ignores it). If a central that had a session lately has not
  used the service 2 s later (awake time), R makes the system drop that link. I handles a reset in any state, also without a session.
- **R holds the link of an authenticated I** (on Android `BluetoothGattServer.connect` without autoConnect, on the link that is up), because Android ends a link that no app holds 4 s after
  its last L2CAP channel closed, which is after the sound of every call. Nobody else is held. R lets go when it ends the session, when the link is lost (so that no attempt of its own
  stays behind), and with its process. Then a cancelled connection is really gone.
- **A new link can be silent** (seen once on the test phone: it came 4 ms before the loss of the old one was reported, and no GATT request was answered). So
  I uses the service within 6 s after it connected (R: awake time). If a central that had a session lately under the same address does not, R makes the system drop that
  link, at most 3 times in 10 minutes. Centrals that R does not know by their address are never dropped for that.
- R answers writes for a session it no longer has with an error, never with success.

## Test vectors

Each implementation writes `test-vectors/transport-v1.<kotlin|swift>.json`; compare with `jq -S`.

```
{ "version": 1,
  "fragmentation": [ { "length", "limit", "first_seq", "fragments": [hex] } ],
  "mdns": { "device_id", "nonce", "tag", "n", "t" },
  "pair_url": string }
```

- fragmentation: message byte i = i mod 256; every combination of length in 1, 15, 16, 165, 600 and limit in 20, 182, 512,
  in that nested order (length outer), each with first_seq 0; then length 165, limit 20, first_seq 62.
- mdns: device_id = `000102030405060708090a0b0c0d0e0f`, nonce = `a0a1a2a3a4a5a6a7`; hex except `n` and `t`.
- pair_url: the QR string of `crypto.md` with `S_R` and `pairing_secret` from its vectors, the device_id above, expiry 1800000000.
