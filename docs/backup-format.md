# SimBridge backup file, version 1

The file that "Backup" of the iPhone app writes and reads (N-22). Code: `ios/SimBridge/Backup`, `ios/SimBridge/Store/BackupStore.swift`; tests: `ios/Tests/Unit/BackupTests.swift`. All numbers are big-endian.

## Header, 26 bytes, not encrypted

| Bytes | What |
|---|---|
| 4 | `SBBK` |
| 1 | version, 1 |
| 1 | key derivation, 1 = PBKDF2-HMAC-SHA256 |
| 4 | iterations (written: 600000; read: 100000 to 5000000) |
| 16 | salt, random, new for each file |

Key: 32 bytes of PBKDF2 over the passphrase (Unicode NFKC, then UTF-8) and the salt. The app asks for 8 characters at least; a short passphrase can be guessed by whoever has the file, which no file format prevents.

## Pieces, to the end of the file

Each: 4 bytes length of what follows (16 to 262160), then AES-256-GCM ciphertext and its 16 byte tag.

- Nonce: 4 zero bytes and the number of the piece as 8 bytes, from 0. A key is used for one file only.
- Authenticated: the header and one byte, 1 for the last piece and 0 for the others. So nothing can be changed, left out, reordered, added or cut off unnoticed.
- The last piece may be empty. A wrong passphrase and a changed file look the same.

## Content

The pieces together are UTF-8 lines, each ended by `\n`, each a JSON object with one member. What a reader does not know it skips. Dates are seconds since 1970, with fractions; `Data` is base64.

1. `head`: `version` 1, `created`, `phone` (a digest of the Android phone's identity, or absent).
2. `thread`, any number: `id` (UUID, only inside this file), `address` (empty for a group), `phoneID` (Android's thread id), `isPinned`, `isComplete`, `members` (groups only), `isMuted` (only when true).
3. `message`, oldest first: `thread`, `date`, `order`, `text`, `isOutgoing`, `status` (0 sending, 1 sent, 2 delivered, 3 failed), `subscription`, `phoneID`, `phoneDateMs`, and for an MMS `mms` (`id`, `dateMs`, `phoneThreadID`, `sender`, `subject`, `isTextCut`, `isNotDownloaded`, `parts`).
4. `call`: `phoneID`, `dateMs`, `address`, `seconds`, `kind` (1 incoming, 2 outgoing, 3 missed, 4 rejected, 5 blocked), `subscription`.
5. `end`, the last line: `threads`, `messages`, `calls`, how many of each there are. Another number, or no such line: damaged, and nothing is imported.

Not in it: pictures, contacts, settings, scheduled texts, what was deleted on the iPhone.

## Import

The whole file is checked before anything is stored. Then, in parts, each stored or not at all; repeating it adds nothing.

- With the same phone paired (`phone`), Android's numbers are kept: later history is the same messages, and what came since the backup is fetched.
- With another phone its numbers are dropped: a conversation is never asked for under a number of the old phone, pictures of MMS are gone, and a message that Android moved to the new phone by itself is recognized by address, time and text.
- With the same phone, nothing older than the import is taken away again because Android does not have it any more (`protocol/rows.md`).
- Nothing imported is unread or announced, and nothing is sent: what was on its way is "not confirmed".
