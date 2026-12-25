# Architecture

Explanation. How the server works inside, and why.

## One thread for the network

One thread accepts the connections and serves them all without blocking. A slow client cannot hold a thread, because no
client has one. The state of the connections needs no locks.

Your code never runs on this thread. Listeners and the write handler run on the callback executor, so a slow listener does
not delay other clients.

## One memory, one lock

The memory is octets, as in a CPU. A job reads or writes all its items under one lock, so a client never sees one half of a
value. The application uses the same lock for `get` and `set`.

The server does not know what the octets mean. Your application gives the type when it calls `get` or `set`, and the client
gives its own. Both must agree.

## A write, step by step

1. The address must exist.
2. The policy must allow it.
3. The length must fit.
4. The write handler decides, if there is one. Other jobs of the connection continue meanwhile.
5. The server stores the octets, answers, and tells the listener.

## Limits first

The server computes the length of an answer before it copies one octet. A small request that asks for a lot gets an error,
not memory. Every other bound works in the same way: check, then use. [Configuration](../reference/configuration.md) lists
the limits.
