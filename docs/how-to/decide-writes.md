# Decide writes

How-to guide. Use this for a gateway: the client gets a success only after the device behind the server accepted the
value.

```java
S7Address setpoint = S7Address.parse("DB2.DBW0:INT");
WriteHandler handler = event -> {
    if (!event.touches(setpoint)) {
        return CompletableFuture.completedFuture(ReturnCode.SUCCESS);
    }
    return sendToDevice(event.data()).thenApply(ok -> ok ? ReturnCode.SUCCESS : ReturnCode.HARDWARE_FAULT);
};
S7Server server = S7Server.builder(address)
        .memory(memory)
        .policy(AccessPolicy.builder().allowDataBlock(2).build())
        .writeHandler(handler, Duration.ofSeconds(1))
        .build();
```

1. Write a handler that returns a stage. Do not wait inside the handler.
2. Complete the stage with `SUCCESS` to store the value, or with another code to refuse it.
3. Choose a time limit shorter than the timeout of the clients.

## Decide writes by name

`S7PlusServer` has the same method. Its handler gets the name of a variable, and answers with `true` or `false`.

```java
SymbolWriteHandler handler = event -> {
    if (!event.name().equals("Tank.setpoint")) {
        return CompletableFuture.completedFuture(false);
    }
    return sendToDevice(event.value());
};
S7PlusServer server = S7PlusServer.builder(bind)
        .memory(memory)
        .policy(AccessPolicy.builder().allowDataBlock(1).build())
        .writeHandler(handler, Duration.ofSeconds(1))
        .build();
```

A client that writes an array gives one call for each element, for example `Tank.counts[2]`. The time limit is for the whole request.
While a decision is open, the next requests of this client wait.

## Know the limits

The policy comes first: the handler sees only the writes that the policy allows.

With S7comm, a client can write several variables with one address. `touches` tells whether a write changes a part of a variable.

When the time limit passes, or the stage fails, the server refuses the write and stores nothing. `S7Server` answers with a hardware fault, `S7PlusServer` with a refused access. The device can
have taken the value all the same. Read the value from the device again after such a failure.
