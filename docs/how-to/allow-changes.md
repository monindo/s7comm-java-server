# Allow changes

How-to guide. By default, clients can only read. Allow only what your clients need.

## Allow with a policy

```java
AccessPolicy policy = AccessPolicy.builder()
        .allowDataBlock(2)
        .allowArea(S7Area.MARKERS)
        .allowClock()
        .allowControl()
        .build();
```

| Method | What clients can do |
|---|---|
| `allowDataBlock` | Write in one data block |
| `allowArea` | Write in a whole area. `DATA_BLOCK` opens every data block |
| `allowClock` | Set the clock that the server shows. The clock of the host does not change |
| `allowControl` | Change the state that the server shows, with a stop or a start |

Put the values that clients may write into a data block of their own. Then one `allowDataBlock` is enough.

## Serve known hosts only

```java
S7Server server = S7Server.builder(address)
        .memory(memory)
        .policy(policy)
        .allowPeers(new IpNetwork(InetAddress.getByName("127.0.0.0"), 8))
        .onStateChange(state -> System.out.println(state == CpuState.STOP ? "stopped" : "started"))
        .build();
```

Call `allowPeers` once for each network. The server closes the connections of other hosts at once.

An IP address is not a proof of identity. Use a firewall too.

## Handle a stop

The server continues to answer after a stop. `onStateChange` tells your application, and your application decides what to
do.
