# Security policy

SimBridge carries texts, calls and call sound between two phones, so security reports matter a lot.

## Reporting a vulnerability

**Do not open a public issue.** Report it privately through GitHub:
[Security › Report a vulnerability](https://github.com/hossein9dehghan/simbridge/security/advisories/new).

Please include the build, the phones, and the steps to reproduce. You will get an answer within a week. Once a fix is
released, the advisory is published, with credit if you want it.

## Scope

- The pairing, handshake and encryption between the phones ([`protocol/crypto.md`](protocol/crypto.md)).
- The Android helper that runs with the shell user's rights for call sound, and how the app talks to it.
- Anything that leaks message text, numbers, names, codes or keys into logs, files or other apps.

Only the latest release is supported.
