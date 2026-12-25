# Report a protocol anomaly

How-to guide. A protocol anomaly is a message of a client that the server cannot decode. Either the client or the server is at
fault. Send it, and the maintainers can find the cause.

## Turn on the reports

```java
S7Server server = S7Server.builder(address)
        .anomalyReports(true)
        .build();
```

The server then writes one line for each anomaly to the `System.Logger` named `com.monindo.protocol.s7comm.anomaly`, at the level
`WARNING`. It sends nothing to the network or to the maintainers. By default, `System.Logger` writes to `java.util.logging`.

The detail of the diagnostic event ends with `(report <id>)`. Search the log for this id to find the line.

## Read the line before you send it

The line holds one message without its values, passwords, names and blocks. Data block numbers and addresses stay. If one of them must
stay private, do not send the line. The reference "Anomaly reports" of s7comm-java-common lists every field.

## Open the issue

1. Search the issues of the library for the signature, for example `service/SECURITY_MALFORMED/read/9c32`.
2. If an issue has it, add your line there. Otherwise, open the link in the line.
3. Paste the whole line.
4. Give the model and the firmware of the client.

A line that says `possible security issue in the library` must not go to a public issue. Send it as the
[security policy](../../SECURITY.md) says.
