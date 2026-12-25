# Security

Explanation. What the protocol lacks, what the server does, and what you must do.

## What the protocol lacks

Classic S7 has no encryption and does not prove who a client is. Any host that reaches the server can read everything in its
memory. Any host that the policy lets write can write.

No server library can change this for classic S7. S7comm-plus is better: `S7PlusServer` accepts only TLS by default, and it can ask for a
password. A client must check the certificate of the server, or an attacker can take its place.

## What the server does

- It refuses every change until you allow it, and it names the setting in an event.
- It binds only the address that you give. It opens nothing before `start()`.
- It bounds connections, time and memory, in total and for each host.
- It checks every length before it uses it. A faulty message ends one connection, not the server.
- It never puts unescaped text from the network into an event.
- With a password, `S7PlusServer` gives no name and no value before the client has sent it. Three wrong passwords end the
  connection.
- It gives no version and no host name unless you set an identity.

## What you must do

1. Bind the address of the network that needs the server, not every address.
2. Restrict the hosts with a firewall, and with `allowPeers`.
3. Put into the memory only what every client may read.
4. Allow writes in as few data blocks as possible, and check the values before you use them.
5. Never let a value from a client act on a machine without the protections of the machine itself.
6. Never open port 102 to the Internet.
7. Use a long password for `S7PlusServer`. The protocol lets an attacker try again on a new connection.

[SECURITY.md](../../SECURITY.md) says how to report a vulnerability.
