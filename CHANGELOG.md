# Changelog

The most important changes of each version, the most recent first.

## 0.2.2 - 2026-12-30

- Security: a subscription of `S7PlusServer` now keeps one timer, which ends with the subscription and with its connection.
- Security: before, a client that connected again and again could load the I/O thread without a bound, through these timers.
- `close` of `S7Server` and `S7PlusServer` no longer fails with `RejectedExecutionException` after the I/O thread ended by itself.
- An I/O thread that ends on an error now gives a `HANDLER_ERROR` event before it closes its connections. This comes from s7comm-java-common 0.2.2.

## 0.2.1 - 2026-12-27

- Read answers and cyclic data give `CHAR`, `INT` and `REAL` elements the transport sizes 9, 5 and 7. Before, they had
  the transport size 4. The octets are the same.

## 0.2.0 - 2026-12-25

First version.

- Serve data blocks, markers, inputs, outputs, periphery, timers and counters.
- Refuse writes, clock settings, stops and starts by default. An access policy allows them.
- `S7PlusServer`: S7comm-plus over TLS, with names of variables, subscriptions and a password.
- `S7PlusServer.load`: replace the variables with connections open. The server gives checksums, and refuses a wrong one.
- `S7PlusServer` also serves clients without TLS, after `weakestSecurity` permits it.
- Decide writes in the application before the answer, by address and by name.
- For the tests of a client: decide the answer to each request, and announce a state to the clients.
- `S7PlusServer.selfSignedCertificate`: make a certificate to keep for the next starts.
- Send the changes to clients that subscribe. Answer reads with the short address form.
- Reports of protocol anomalies, off by default.
- Answer status lists, the clock and block lists.
- Answer common client libraries that read the identification at fixed positions, or send user data without the request type.
- Bound the connections, the time and the memory of clients.
