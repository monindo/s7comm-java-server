# Serve names

How-to guide. Give variables with names to S7comm-plus clients, as an S7-1500 with optimized data blocks does.

## Describe the variables

```java
SymbolMemory memory = SymbolMemory.builder()
        .dataBlock(1, "Tank", tank -> tank
                .variable("level", S7Type.REAL)
                .array("counts", S7Type.INT, 1, 10))
        .build();
memory.set("Tank.level", S7Value.real(12.5f));
```

`array` takes the first and the last index of each dimension.

## Change the variables while the server runs

```java
server.load(newMemory);
```

This is the download of another program. The connections stay open. A client that still uses an address of the old variables gets an
error if it sent the checksum of the variable. Without a checksum, it can get another variable, as with a CPU.

To test a client with a CPU that gives no checksums, call `withoutChecksums()` on the builder of the memory.

What a CPU does with an open subscription is not known. This server goes on with the same addresses.

## Start

```java
S7PlusServer server = S7PlusServer.builder(bind)
        .memory(memory)
        .identity(new CpuIdentity("6ES7 512-1CK01-0AB0", "2.9.0", "", "tank server", "", "", ""))
        .policy(AccessPolicy.builder().allowDataBlock(1).build())
        .password(password)
        .build();
server.start();
System.out.println("certificate " + server.certificateSha256());
```

`bind` is the local address, for example `new InetSocketAddress("192.0.2.20", 102)`.

Without `policy`, clients can only read. To decide each write in your code, see [Decide writes](decide-writes.md#decide-writes-by-name). Without `password`, every client that reaches the server can read.

A password needs an identity. Clients choose the form of the password from the order number and the firmware. The identity above
works with every client that we tried. Firmware 3.1 or later needs Java 25 on the
server: without it, `build()` fails and says so.

## Give the certificate to the clients

A new server makes its own certificate at each start. The SHA-256 then changes too. To keep one certificate, store it in a file:

```java
KeyStore store;
if (Files.exists(file)) {
    store = KeyStore.getInstance(file.toFile(), password);
} else {
    store = S7PlusServer.selfSignedCertificate("tank-server", password);
    try (OutputStream out = Files.newOutputStream(file)) {
        store.store(out, password);
    }
}
S7PlusServer server = S7PlusServer.builder(bind)
        .certificate(store, password)
        .build();
```

The file has the private key of the server. Let only the user of the server read it.

Send the SHA-256 to the users of the clients by a way that you trust.

## Accept clients without TLS

Some old clients have no TLS. By default the server refuses them.

**Danger:** without TLS, everybody on the network can read the values and forge a session.

```java
S7PlusServer server = S7PlusServer.builder(bind)
        .memory(memory)
        .weakestSecurity(SessionSecurity.SESSION_KEY)
        .build();
System.out.println("public key " + server.cpuPublicKey());
```

Give the public key to the users of the clients. The server makes a new one at each start. `offerTls(false)` refuses TLS: use it only
to test a client.

## Run both protocols

One port serves one protocol. Start an `S7Server` on another port or on another address. The two memories are separate: copy
the values that both must show.
