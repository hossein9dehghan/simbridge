# SimBridge internet sharing, version 1

Normative, with `transport.md`. R = Android, I = iPhone. Switches the Wi-Fi hotspot of the Android phone from the iPhone, and the same over Bluetooth. Only the switches and
their state travel here; the internet itself goes over the hotspot or Bluetooth, outside SimBridge. The one exception is the proxy below ("VPN").

## Messages

- **SharingRequest** (I to R): `GET` asks, `ON` and `OFF` switch. R answers every one with **SharingState** (`in_reply_to`), at once, with
  the state after the wish was accepted: STARTING, STOPPING, or what it is already. R never waits for Android before answering.
- **SharingState** without `in_reply_to`: R sends it on each change, on the active session, **only if I sent a SharingRequest on that session**.
  It needs no Ack: R does not wait for one and I sends none. Anything that changed is in the newest one; older ones mean nothing.
  R sends at most one per second; the last state is never left out.
- An R that does not know it answers UNSUPPORTED. INVALID_ARGUMENT for an unknown action. BUSY for more than 10 `ON`/`OFF` (both kinds together) in a minute from one
  iPhone, GET is free. There is no other Error: what can go wrong is a state.
- Repeating is harmless: `ON` while STARTING or ON, and `OFF` while OFF, FAILED or STOPPING, change nothing. `OFF` while STARTING stops it.
  `ON` is never queued: what cannot begin now is FAILED or NEEDS_SERVER at once (R may start the server then, so that the user's next `ON` works). I never sends `ON` or `OFF` without the user's touch, and does not
  repeat one after a lost session by itself: it asks with `GET` first.

## States

| State | Meaning |
|---|---|
| OFF | not shared |
| STARTING | Android was asked; ON or FAILED follows, within about 30 s |
| ON | shared; also when the user, not SimBridge, switched it on |
| STOPPING | Android was asked; OFF follows |
| FAILED | the last `ON` did not work, `failure` says why; it is off. Until the next `ON` or a change by the user |
| UNSUPPORTED | no Wi-Fi hotspot on this phone, or no way to switch it that is allowed; the user can only do it in Android's own settings |
| NEEDS_SERVER | the shell server that switches it is not connected. If the hotspot is on all the same, the state is ON and only `OFF` is not possible |

`OFF` that cannot be done leaves the state ON; I shows that it did not go off when no other state came within 15 s.

- `ssid` and `passphrase` are the user's own, as set in Android. R never changes them. When Android does not let R read them,
  `network_unknown` is true, both are empty, and I says where to look them up. `ssid` is empty too when it is not valid UTF-8.
- `clients`, `band`: only with `clients_known` / a value other than unspecified. `internet` is what the Android phone itself is online
  through; NO_INTERNET means a hotspot without internet.
- `ends_in_s`: the timer is set on Android, off by default. Nothing else switches sharing off (over Bluetooth also the safety net): not a lost session, not the end of the app.
- Failure CARRIER includes an entitlement check that failed. I shows the reason in the user's words, never `failure_code`.

## The link itself

Starting a hotspot can take the Android phone off its Wi-Fi (`may_drop_wifi`), and the iPhone changes its network when it joins. So:

- R answers before it touches Wi-Fi. A TCP session may die right after that. Bluetooth carries the session then; I has it connected or
  connects it as in `transport.md`, before it sends `ON` if it can.
- On each new active session I sends `GET` again if its sharing screen is open, or if the last state it knows is STARTING, ON or STOPPING.
- When I has joined the hotspot it may find R there by mDNS as on any Wi-Fi.
- A hotspot without internet makes the iPhone use its mobile data for the rest; that is the iPhone's choice.

## Bluetooth

`bluetooth` in SharingState is the same over Bluetooth (PAN): a switch of its own, `BLUETOOTH_ON` and `BLUETOOTH_OFF`, with the states and rules above. It is on next to the hotspot, or without it. Absent: R
does not know it, and I shows and sends nothing of it (an older R answers INVALID_ARGUMENT). Failure BLUETOOTH: Bluetooth is off, or that part did not start. NEEDS_SERVER, UNSUPPORTED, the carrier's
consent and the user's timer are as with the hotspot; the length of the timer is one setting for both, each runs from its own start.

- iOS lets no app pair or join. I says how: once, in the settings of both phones, the user pairs them (`name` is what iOS lists), and later taps the phone there.
- That pairing is the phones' own and SimBridge has no use for it: R's GATT service, its advertisement and its L2CAP channel stay as they are in `transport.md`, without bonding, and no side may depend on a bond,
  expect one, or identify the other by an address that came with one. It can change what iOS shows of R: after it the two phones may know each other by fixed addresses, and I may see R under a new
  identifier of CoreBluetooth. I connects to what advertises the service, as always.
- **The safety net.** Switching it on can cut the link over Bluetooth. After a `BLUETOOTH_ON` `undo_in_s` runs, at first 60. I answers a state with it with a `GET`, again every 6 s while it is there, and on each new session.
  A `GET` of any paired iPhone, at least 5 s after it went on, is the proof. Without it R switches it off **60 s** after it went on, or after a phone call that goes on then: FAILED, UNDONE. The shell server holds it, so it survives the app
  and its own restart. What the user switches on at R itself, or was on before, needs no proof.
- The proof is of the link, whatever carries it. I connects Bluetooth as in `transport.md` whether or not Wi-Fi carries the session.

## VPN

Android does not let the devices that share its internet use its VPN. R can pass on what they ask for, as an HTTP proxy of its own.

- R's user has one switch, **off by default**. While it is off, `vpn` is NOT_ALLOWED and nothing listens. I cannot change it and says where it is. Absent: R does not know it, I shows nothing.
- It listens on R's own IPv4 addresses in the networks that R shares (hotspot, Bluetooth) and on no other, and only while the link is on (its foreground service is what Android lets work on while the phone sleeps). It serves only devices whose address is
  of that same network and not R's own. Never on the network that R itself is a guest in, the mobile network, or the loopback.
- **Out through the VPN only.** Every socket and every name goes through the one network object of Android that is the app's default network, while that is a VPN. Is there none, or does it not carry the app, every request is
  answered with 503 and nothing goes out. When it ends, everything that is open ends with it. There is no setting to go out without it.
- NO_VPN still serves `/proxy.pac`, and that file names the proxy without "or directly": iOS goes out directly when it cannot load the file, and that would be a bypass without a word. So while R shares and the user allows it, the file is there.
- `CONNECT host:port`, and plain HTTP with the whole URL in the request; one request on each connection of plain HTTP. Anything that two readers could understand differently is refused: two lengths, a length and chunks, folded lines, users in URLs.
- **Not to R's networks.** A name is resolved through the VPN once, and only its public addresses are connected to: nothing of the loopback, link-local, private and shared address space, multicast, the same embedded in IPv6 (mapped,
  NAT64, 6to4), or R's own addresses. Otherwise 403.
- Limits: 192 connections, 96 from one device; 16 KiB and 10 s for the head of a request, 100 headers; 10 s to connect; 60 s for an answer; 5 min without a byte in a tunnel.
- No authentication: who may join the network may use it. R logs, counts and keeps no hosts, addresses or bytes.
- `pac_url` is for iOS: Settings › Wi-Fi › the network › Configure Proxy › Automatic. Its address changes when Android gives the hotspot another one. iOS has no such setting for Bluetooth; `bluetooth_pac_url` is for other devices.
- What ignores the proxy of the network (for example UDP) goes out without the VPN, as Android does it. I and R say so, and that only a VPN may be shared that the user may use and share.

## Privacy

The addresses in `vpn` are of no use outside the shared network. `name` is shown, not stored.

Name and passphrase go only over an encrypted control session, only to an iPhone that asked in that session. They are not stored by either side (the iPhone's
own list of known networks is not ours), not logged, and not in notifications. I hides the passphrase until it is tapped.
