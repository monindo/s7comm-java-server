# Test a client

How-to guide. Use the server in the tests of a client, and let it play the faults of a CPU.

## Decide the answers

```java
RequestHandler handler = event -> CompletableFuture.completedFuture(switch (event.kind()) {
    case READ -> RequestDecision.codes(event.addresses().stream()
            .map(a -> a.dataBlock() == 9 ? ReturnCode.NOT_FOUND : ReturnCode.SUCCESS).toList());
    case WRITE -> RequestDecision.error(0x8104);
    default -> RequestDecision.proceed();
});
S7Server server = S7Server.builder(address)
        .memory(memory)
        .requestHandler(handler, Duration.ofSeconds(1))
        .build();
```

1. Write a handler that returns a stage. Do not wait inside the handler.
2. Choose the decision from the kind of the request and its addresses.
3. Give the handler to `requestHandler`, with a time limit.

| Decision | What the client sees |
|---|---|
| `proceed()` | The usual answer |
| `codes(list)` | A return code for each address. `SUCCESS` gives the usual answer |
| `error(code)` | A refusal of the whole request. 0x8104 is the answer of a CPU without PUT/GET |
| `silence()` | No answer |
| `close()` | The connection ends without an answer |

To refuse a block and accept its parts, look at `octets()` of each address.

The handler cannot permit a write that the `AccessPolicy` refuses.

## Announce a state

`server.announce(CpuState.STOP)` changes the state and tells every client, as some CPUs do. `server.state(CpuState.STOP)`
changes it without a message.

## Set limits

Set `pduLength` and `connections` in `ServerLimits` to play a small CPU.

## Count the requests

`server.statistics().count(DiagnosticEvent.Type.REQUEST)` gives the number of requests that arrived. The handler sees each
one, except the negotiation of the connection.
