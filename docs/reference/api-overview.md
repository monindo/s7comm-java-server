# API overview

Reference. The Javadoc has the details of each class.

| Class of `com.monindo.protocol.s7comm.server` | Role |
|---|---|
| `S7Server` | The server: start, address, state, statistics, close |
| `S7Server.Builder` | The settings; see [Configuration](configuration.md) |
| `S7Memory` | The data: areas, `get` and `set` |
| `AccessPolicy` | What clients may change |
| `ServerLimits` | The bounds of connections, time and memory |
| `IpNetwork` | A block of addresses for `allowPeers` |
| `WriteEvent` | A write of a client: who, where and what |
| `WriteHandler` | Decides a write before the answer |
| `RequestHandler`, `RequestEvent`, `RequestDecision` | Decide how the server answers each request, for tests |

The addresses, types and values come from the package `com.monindo.protocol.s7comm`: `S7Address`, `S7Value`, `S7Type`,
`S7Data` and `ReturnCode`. The package `com.monindo.protocol.s7comm.diagnostics` holds the events and the counters.

## Threads

`S7Server` and `S7Memory` are safe for use by many threads. One thread serves all the connections. Listeners and the write
handler run on the callback executor. Do not block there, unless you give an executor with several threads.
