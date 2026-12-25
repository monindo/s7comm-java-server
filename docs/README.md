# Documentation of s7comm-java-server

## Tutorial

- [Run your first server](tutorials/first-server.md): from an empty project to a value that a client reads and writes.

## How-to guides

- [Allow changes](how-to/allow-changes.md): writes, the clock, stop and start, and known hosts only.
- [Serve names](how-to/serve-names.md): variables with names, over TLS.
- [Decide writes](how-to/decide-writes.md): pass a write to a device before the client gets its answer.
- [Test a client](how-to/test-a-client.md): refuse an address, stay silent, close a connection.
- [Observe the server](how-to/observe-the-server.md): events and counters.
- [Report a protocol anomaly](how-to/report-a-protocol-anomaly.md): log a message that does not decode, and send it.
- [Troubleshoot](how-to/troubleshoot.md): from a symptom to its cause.

## Reference

- [API overview](reference/api-overview.md)
- [Configuration](reference/configuration.md)
- [Supported services](reference/supported-services.md)
- [Error codes](reference/error-codes.md)
- [Compatibility](reference/compatibility.md)
- [Glossary](reference/glossary.md)

The Javadoc describes every class and method.

## Explanation

- [Architecture](explanation/architecture.md): how the server works.
- [Security](explanation/security.md): what the server protects, and what it cannot protect.
