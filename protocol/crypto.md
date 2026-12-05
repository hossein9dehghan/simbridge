# SimBridge crypto, version 1

Normative spec for the Kotlin (`protocol/kotlin`) and Swift (`protocol/swift`) implementations.
Both MUST produce byte-identical results for the test vectors in `test-vectors/`.

## Conventions

- **I** = initiator = iPhone (BLE central). **R** = responder = Android (BLE peripheral, owns the SIM).
- All integers big-endian. `||` = concatenation. Strings are ASCII, no terminator.
- **Public keys**: P-256, SEC1 uncompressed (`0x04 || X || Y`, 65 bytes).
- **ECDH(priv, pub)**: P-256 shared secret = the 32-byte X coordinate (what both JCA `KeyAgreement("ECDH")` and CryptoKit `sharedSecretFromKeyAgreement` return).
- **HKDF**: HKDF-SHA256 (RFC 5869). `Extract(salt, ikm)`, `Expand(prk, info, len)`.
- **HMAC**: HMAC-SHA256. MAC comparisons MUST be constant-time.
- **AEAD**: AES-256-GCM, 12-byte nonce, 16-byte tag.

## Keys

| Key | Owner | Storage | Lifetime |
|---|---|---|---|
| `s_I` / `S_I` | iPhone static | Secure Enclave (`SecureEnclave.P256.KeyAgreement`) | until unpaired |
| `s_R` / `S_R` | Android static | Android Keystore (`PURPOSE_AGREE_KEY`); before Android 12, which has no ECDH there, a software key that a Keystore key encrypts | until unpaired |
| `e_I`, `e_R` | ephemeral | memory | one connection |
| `pairing_secret` | Android, shown in QR | memory | single use, 5 minutes |

Implementations MUST access static keys only through an "agree(peerPublicKey) → 32 bytes" abstraction,
so hardware-backed keys work. Tests use software keys.

## Pairing QR

Android shows a QR encoding:

```
simbridge://pair?v=1&k=<S_R>&id=<device_id>&c=<pairing_secret>&e=<expiry>
```

`k`, `id` (16 random bytes), `c` (16 random bytes) are base64url without padding; `e` is Unix seconds.
Unknown query items are ignored; a repeated or missing known item is rejected. Only R enforces `e`: the iPhone must not
refuse a code because of its own clock, it shows R's refusal instead.
The iPhone stores `S_R` and `id`, then runs the handshake in **pair** mode with `pairing_secret`.
Android discards `pairing_secret` after one successful pairing, on expiry, or after 5 failed pair-mode handshakes
(only those that reached ServerFinished count, see `transport.md`).

**`pairing_secret` MUST be 16 uniformly random bytes and MUST NOT be shortened (e.g. to a typed PIN).**
R sends ServerFinished before I proves anything, so whoever starts a pair-mode handshake obtains `mac_R` and can
try to guess the secret offline. 128 bits make that infeasible; a short PIN would be broken instantly.

## Handshake

Four messages. The first byte of each is its type. ClientHello and ServerHello enter the transcript `th` whole
(type byte included); the two Finished messages are computed over `th` and are not part of it.
On stream transports, handshake messages use the same 4-byte length framing as records (see below).

```
ClientHello    I → R   0x01 | version=0x01 | mode | E_I (65) | S_I (65) | nonce_I (32)    = 165 bytes
ServerHello    R → I   0x02 | version=0x01 | E_R (65) | nonce_R (32)                      =  99 bytes
ServerFinished R → I   0x03 | mac_R (32)                                                  =  33 bytes
ClientFinished I → R   0x04 | mac_I (32)                                                  =  33 bytes
```

`mode`: `0x01` = pair, `0x02` = resume. `nonce_*`: 32 random bytes.

**R on ClientHello**: reject unknown version or mode. In resume mode, if `S_I` is not a paired key, close
without replying. In pair mode, if no unexpired `pairing_secret` exists, close without replying.
Validate that `E_I` and `S_I` are valid points on the curve (both libraries do this when parsing).

**Key schedule** (both sides):

```
th   = SHA-256("SimBridge-v1 handshake" || ClientHello || ServerHello || S_R)

dh1  = ECDH(e_I, E_R)    = ECDH(e_R, E_I)
dh2  = ECDH(e_I, S_R)    = ECDH(s_R, E_I)
dh3  = ECDH(s_I, E_R)    = ECDH(e_R, S_I)

ikm  = dh1 || dh2 || dh3                       (resume)
ikm  = dh1 || dh2 || dh3 || pairing_secret     (pair)

prk  = Extract(salt = th, ikm)

fk_R = Expand(prk, "SimBridge-v1 finished R", 32)
fk_I = Expand(prk, "SimBridge-v1 finished I", 32)
mac_R = HMAC(fk_R, th)
mac_I = HMAC(fk_I, th)

session_id = Expand(prk, "SimBridge-v1 session id", 16)

key(channel, dir) = Expand(prk, "SimBridge-v1 " || channel || " " || dir, 32)
   channel ∈ {"control", "audio"}, dir ∈ {"i2r", "r2i"}
```

Why: `dh2` authenticates R to I (only the holder of `s_R` can compute it); `dh3` authenticates I to R.
In pair mode R does not know `S_I` yet; it learns it from ClientHello and is protected because only
someone who scanned the QR knows `pairing_secret`. Fresh ephemerals give every connection new keys.

**Order**: R sends ServerHello then ServerFinished. I verifies `mac_R` (constant-time) and aborts on
mismatch, then sends ClientFinished. R verifies `mac_I`; in pair mode it now stores `S_I` as paired and
burns `pairing_secret`. Neither side sends records before its peer's Finished has been verified
(R: after ClientFinished; I: after ServerFinished). Any failure closes the connection with no detail.

## Records

Each channel and direction has its own key and its own counter, starting at 0 and incremented by 1 per record.

```
record = type (1) | counter (8) | ciphertext | tag (16)
nonce  = 0x00000000 (4) || counter (8)
aad    = type || counter
```

Record types: `0x10` = protobuf `simbridge.v1.Envelope` (control channel), `0x20` = Opus frame (audio channel).

The receiver MUST reject (and close the connection on) a record whose counter is not exactly the next
expected value, whose type is not allowed on that channel, or whose tag does not verify. A sender MUST
close the connection before its counter would wrap (it never will in practice; reconnect re-keys).

## Transports

The handshake and records are transport-independent. v1 runs over BLE (GATT for control, L2CAP for audio)
and over Wi-Fi on the local network (TCP; one connection per channel, each with its own full handshake).
Every new connection on any transport performs a full handshake; keys are never shared across connections.
Datagram transports (UDP) are out of scope for v1: they need a replay window instead of strict counters (v2).

## Framing on stream transports (L2CAP, TCP)

```
frame = length (4, = len(record)) || record
```

Maximum record length 1 MiB. GATT fragmentation is specified separately (P1-02).

## Test vectors

Deterministic inputs (hex = SHA-256 of the ASCII label, used as-is):

| Name | Label | Value |
|---|---|---|
| `s_I` private scalar | `simbridge-test-s_I` | `4cc7b0331a3f2d0ab6a9c42c330f66c3290c05a9543cc0fbdaa9c2fa6ed18276` |
| `s_R` private scalar | `simbridge-test-s_R` | `83e194d25242e383b2dad1522f61bb4d01506740a3e12bb032f35d2e7c8cd2df` |
| `e_I` private scalar | `simbridge-test-e_I` | `8224199911f394c999099165d9f53224d6126ba1479d8e434ec06368753d5cc4` |
| `e_R` private scalar | `simbridge-test-e_R` | `48b1257f0feeb503ec692c50558b9453007fdb137f7e11900f48af58950ce690` |
| `nonce_I` | `simbridge-test-nonce_I` | `3248af49253a6ad52e87d4e7a50ffc79ca570e2fccb15266c7bc772ff588ff73` |
| `nonce_R` | `simbridge-test-nonce_R` | `247d7b73197c8ccb3e0c7ad1e20cb432480c293d18a41a91089730a9b39fdc34` |
| `pairing_secret` | first 16 bytes of `simbridge-test-pairing` | `325d729bc09e269a1387fbaa16f304b8` |

For **each mode** (`pair`, `resume`) the vector file records: `S_I`, `S_R`, `E_I`, `E_R`, ClientHello,
ServerHello, `th`, `dh1`, `dh2`, `dh3`, `prk`, `fk_R`, `fk_I`, ServerFinished, ClientFinished,
`session_id`, the four channel keys, and these records:

| # | channel | dir | type | counter | plaintext (UTF-8) |
|---|---|---|---|---|---|
| 1 | control | i2r | 0x10 | 0 | `hello from iPhone` |
| 2 | control | i2r | 0x10 | 1 | `سلام` |
| 3 | control | r2i | 0x10 | 0 | `hello from Android` |
| 4 | audio | r2i | 0x20 | 0 | 40 bytes `0x00..0x27` (hex input) |

**Canonical file: `test-vectors/handshake-v1.json`** (keys sorted, as produced by `jq -S`). It was generated
independently by the Kotlin and Swift implementations (`handshake-v1.kotlin.json`, `handshake-v1.swift.json`),
which matched exactly. Any implementation change must keep `jq -S` of its output identical to the canonical file.

`inputs` field names: `s_I`, `s_R`, `e_I`, `e_R`, `nonce_I`, `nonce_R`, `pairing_secret` (16 bytes; implementations
MUST reject any other length in both handshake roles).

Vector JSON schema: `{ "version": 1, "inputs": {...}, "modes": { "pair": {...}, "resume": {...} } }`,
all byte strings as lowercase hex, `type` and `counter` as JSON numbers (e.g. `16`, `0`), keys named exactly as above (`client_hello`, `server_hello`, `server_finished`,
`client_finished`, `key_control_i2r`, ..., `records: [{ "channel", "dir", "type", "counter", "plaintext_hex", "record_hex" }]`).
