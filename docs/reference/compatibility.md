# Compatibility

Reference. What the server was tested against. No test with a physical device took place yet.

Last complete run: version 0.2.0, on 2026-12-25.

## Classic S7

| Peer | Date | Result |
|---|---|---|
| A protocol test tool that sends 58 scenarios, with writes allowed | 2026-12-25 | 54 as expected, 2 differ by choice (below), 2 do not apply |
| The same tool, with 320 mutated messages | 2026-12-25 | The server stays up and serves |
| s7comm-java-client | 2026-12-25 | 21 of 21 checks |

Ten independent client libraries ran against the server on 2026-12-25, with every change allowed, then with the default policy:

| Client library | Checks passed |
|---|---|
| Snap7 | 56 of 56 |
| python-snap7 | 72 of 72 |
| S7netPlus | 48 of 48 |
| nodeS7 | 42 of 42 |
| rust7 | 28 of 28 |
| Apache PLC4X | 39 of 40 |
| pyS7 | 44 of 46 |
| Moka7 | 47 of 50 |
| gos7 | 50 of 58 |
| s7connector | 21 of 24 |

In our analysis, each check that fails comes from a limit of the client library. Several also fail against another server.

## S7comm-plus

These clients ran against `S7PlusServer` on 2026-12-25, without a password, with the old form of the password, and with the new form. Every
check passed.

| Client library |
|---|
| s7commplus-python |
| s7commplus-go |
| s7commplus-java |
| s7comm-java-client |

The same clients also ran without TLS, with a session key of an S7-1500 and of an S7-1200, and without any protection. Every check passed,
with one exception: s7commplus-go opens no session without any protection, because the server offers a session key.

The new form of the password needs Java 25 or later on the server.

## Known differences from other servers

- `INT` and `REAL` elements come with the transport size for octets. Clients take the length from it, so the value is the
  same.
- A write with the short form of a data block address, 0xB0, is refused.
- Clients can write timers and counters when the policy allows it. Many CPUs refuse this write.
