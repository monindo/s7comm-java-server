# Run your first server

Tutorial. You run a server on your own computer, and a client reads and writes a value. It takes about ten minutes.

## What you need

- JDK 21 or later and Maven.
- An S7 client, for example s7comm-java-client.

## Step 1: add the library

Add the Maven repository of Monindo and the library to your `pom.xml`:

```xml
<repository>
    <id>monindo</id>
    <url>https://maven.monindo.com</url>
</repository>
```

The `repository` element goes into `repositories`, and the `dependency` element into `dependencies`:

```xml
<dependency>
    <groupId>com.monindo.protocol</groupId>
    <artifactId>s7comm-server</artifactId>
    <version>0.2.0</version>
</dependency>
```

## Step 2: make the memory

```java
S7Memory memory = S7Memory.builder().dataBlock(1, 256).dataBlock(2, 16).area(S7Area.MARKERS, 16).build();
memory.set("DB1.DBD4:REAL", S7Value.real(12.5f));
```

The memory has two data blocks and 16 octets of markers. Every octet is 0 until you set it.

## Step 3: start the server

Use the loopback address, so that only programs on your computer reach the server. Port 0 takes a free port.

```java
private final InetSocketAddress address = new InetSocketAddress(InetAddress.getLoopbackAddress(), 0);
```

```java
AccessPolicy policy = AccessPolicy.builder().allowDataBlock(2).build();
S7Server server = S7Server.builder(address)
        .memory(memory)
        .policy(policy)
        .onWrite(event -> System.out.println(event.client() + " wrote " + event.address()))
        .build();
server.start();
System.out.println("listening on " + server.address());
```

The program prints the address and the port.

## Step 4: read and write with a client

1. Read `DB1.DBD4:REAL` with the client. The value is `12.5`.
2. Write `1500` to `DB2.DBW0:INT`. The server prints the address of the client and what it wrote.
3. Write to `DB1.DBW0:INT`. The server refuses it, because the policy allows data block 2 only.

## Step 5: use the new value

```java
S7Value setpoint = memory.get("DB2.DBW0:INT");
```

Close the server at the end with `server.close()`, or use a try-with-resources statement.

## What you learned

You served values, and allowed writes in one data block only. Next, read [Allow changes](../how-to/allow-changes.md) or
[Decide writes](../how-to/decide-writes.md).
