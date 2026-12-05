# SimBridge protocol

What the two phones say to each other. R is the Android phone with the SIM, I is the iPhone (or the second Android phone).
The documents are normative; Kotlin (`kotlin/`) and Swift (`swift/`) implement them and are tested against the same
vectors (`test-vectors/`).

| File | What it covers |
|---|---|
| [`simbridge.proto`](simbridge.proto) | Every message (Protocol Buffers), shared by Kotlin and Swift |
| [`crypto.md`](crypto.md) | Keys, pairing QR code, handshake, AES-256-GCM sealing |
| [`transport.md`](transport.md) | Bluetooth LE (GATT, L2CAP), Wi‑Fi (TCP), limits and timers |
| [`calls.md`](calls.md), [`audio.md`](audio.md) | Calls, call sound (Opus), silencing the SIM phone during a call |
| [`mms.md`](mms.md), [`files.md`](files.md), [`scheduled.md`](scheduled.md), [`blocking.md`](blocking.md) | MMS, files, scheduled texts, blocked numbers |
| [`rows.md`](rows.md), [`sync.md`](sync.md) | Read state and deleting on both phones; contacts and call list |
| [`notifications.md`](notifications.md) | Mirrored notifications |
| [`controls.md`](controls.md), [`device.md`](device.md) | Settings of the Android phone, ringing it, problem reports |
| [`sharing.md`](sharing.md) | Internet sharing (hotspot, Bluetooth, VPN) |
| [`several.md`](several.md) | Several devices on one SIM phone |
