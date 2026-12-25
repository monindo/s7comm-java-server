# Observe the server

How-to guide. Follow what clients do, and find refusals and faulty clients.

```java
S7Server server = S7Server.builder(address)
        .memory(memory)
        .diagnostics(event -> System.out.println(event.type() + " " + event.peer() + " " + event.detail()))
        .build();
System.out.println(server.statistics().count(DiagnosticEvent.Type.SECURITY_REFUSED) + " refusals");
```

When 256 events wait for a slow listener, the next ones are lost. The counters of `statistics()` count everything.

| Event | What it tells |
|---|---|
| `CONNECTION_OPENED`, `CONNECTION_CLOSED` | A client came or left. The detail has the reason |
| `SECURITY_REFUSED` | A refusal. The detail names the setting that allows it |
| `SECURITY_MALFORMED` | A message that does not follow the protocol |
| `SECURITY_OVERLOAD` | A client reached a limit. The detail names it |
| `SECURITY_UNEXPECTED`, `SECURITY_UNMATCHED` | A message that a client does not normally send |
| `HANDLER_ERROR` | Your listener or your write handler failed |
| `NETWORK_ERROR` | A socket failed |

Send `SECURITY_REFUSED` and `SECURITY_MALFORMED` to your monitoring. On a quiet network, both mean a wrong setting or
someone who tries.
