# Configuration

Reference. The settings of the two servers and their defaults. The local address has no default.

## `S7Server.builder(bind)`

| Method | Default | Meaning |
|---|---|---|
| `memory` | Empty | The data that clients see |
| `policy` | `AccessPolicy.readOnly()` | What clients may change |
| `limits` | `ServerLimits.defaults()` | The bounds below |
| `allowPeers` | Every host | Networks that the server serves |
| `identity` | The name `s7comm-server`, no order number | What the status lists 0x0011 and 0x001C say |
| `statusList` | None | One more status list |
| `writeHandler` | None | Decides each write that the policy allows |
| `onWrite` | None | Told after each write |
| `requestHandler` | None | Decides how the server answers each request. See [Test a client](../how-to/test-a-client.md) |
| `onStateChange` | None | Told after a stop or a start |
| `clock` | The clock of the host | The time that clients read |
| `anomalyReports` | `false` | Log a report of each [protocol anomaly](../how-to/report-a-protocol-anomaly.md) |
| `callbackExecutor` | One thread of the server | Where listeners run |
| `diagnostics` | None | Receives the diagnostic events |

## Limits

| Component of `ServerLimits` | Default | At the limit |
|---|---|---|
| `connections` | 32 | The new connection closes |
| `connectionsPerPeer` | 8 | The new connection closes |
| `parallelJobs` | 8 | Granted in the negotiation. A write that waits beyond it gets the error 0x8302 |
| `pduLength` | 480 octets | Granted in the negotiation |
| `subscriptions` | 8 for each connection | The new subscription gets an error. 0 refuses them all |
| `handshakeTimeout` | 10 s | The connection closes |
| `idleTimeout` | 10 min | The connection closes, unless the client has a subscription |
| `partialTimeout` | 10 s | The connection closes |

For `S7PlusServer`, `pduLength` has no effect. `parallelJobs` is the number of requests that wait for a decision of `writeHandler`. After
one more, the connection closes.

## `S7PlusServer.builder(bind)`

`policy`, `limits`, `allowPeers`, `onStateChange`, `clock`, `callbackExecutor` and `diagnostics` are as above. The others are:

| Method | Default | Meaning |
|---|---|---|
| `memory` | Empty | The variables that clients see |
| `identity` | The name `s7comm-server`, no order number | Order number and firmware. A password needs both |
| `certificate` | A new certificate, signed by itself | Key and certificate of the server |
| `certificateName` | The name in the new certificate | The host name or the address that clients use |
| `weakestSecurity` | `TLS` | Weakest protection that a client may have: `TLS`, `SESSION_KEY` or `NONE` |
| `offerTls` | `true` | `false` refuses TLS, as old firmware does. It needs `weakestSecurity` |
| `password`, `credentials` | None | What a client must send before it can read |
| `writeHandler` | None | Decides each write that the policy allows. See [Decide writes](../how-to/decide-writes.md) |
| `onWrite` | None | Told after each write |
