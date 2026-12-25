# s7comm-java-server

[![Maven](https://img.shields.io/maven-metadata/v?metadataUrl=https%3A%2F%2Fmaven.monindo.com%2Fcom%2Fmonindo%2Fprotocol%2Fs7comm-server%2Fmaven-metadata.xml&label=maven.monindo.com)](https://maven.monindo.com/com/monindo/protocol/s7comm-server/maven-metadata.xml)
[![Javadoc](https://img.shields.io/maven-metadata/v?metadataUrl=https%3A%2F%2Fmaven.monindo.com%2Fcom%2Fmonindo%2Fprotocol%2Fs7comm-server%2Fmaven-metadata.xml&label=Javadoc&color=blue)](https://maven.monindo.com/com/monindo/protocol/s7comm-server/0.2.0/javadoc/index.html)
[![SBOM](https://img.shields.io/badge/SBOM-CycloneDX-blue)](https://maven.monindo.com/com/monindo/protocol/s7comm-server/0.2.0/s7comm-server-0.2.0-cyclonedx.json)
[![Licence](https://img.shields.io/github/license/monindo/s7comm-java-server)](LICENSE)
[![Java 21](https://img.shields.io/badge/Java-21%2B-orange)](https://openjdk.org/projects/jdk/21/)

A Java server that S7 clients see as a SIMATIC S7 CPU. It speaks classic S7, with addresses, and S7comm-plus over TLS, with
names. Use it as a gateway, to give the data of an application to operator
panels and SCADA systems, or as a simulator for tests. It is part of the
[Monindo protocol libraries](#monindo-protocol-libraries).

`com.monindo.protocol:s7comm-server` · Java 21 or later · AGPL-3.0-only · no runtime dependency outside the JDK and
s7comm-java-common

**Tested against 10 independent S7 client libraries:** 447 of 464 checks pass, and the other 17 meet a known limit of the
client. See the [compatibility matrix](docs/reference/compatibility.md).

## Good at

- Data blocks, markers, inputs, outputs, periphery, timers and counters in one thread-safe memory.
- Values with their type: `memory.set("DB1.DBD4:REAL", …)`.
- [Variables with names](docs/how-to/serve-names.md) over TLS, with a password if you want one: `S7PlusServer`.
- Refusing by default: no client can write, set the clock, stop or start until you
  [allow it](docs/how-to/allow-changes.md).
- [Deciding writes](docs/how-to/decide-writes.md) in your code before the client gets its answer.
- Status lists, clock and block lists, so that common clients find what they ask for.
- Limits on connections, time and memory. A faulty client loses only its own connection.

## Good to know

- Version 0.x: the API can change before 1.0.
- Not yet tried with a physical panel or CPU as the client. Test with your equipment before you rely on it.
- The server runs no program and gives no blocks. It is not a replacement for a CPU.
- Classic S7 has no encryption and no authentication. Read [Security](docs/explanation/security.md).
- Every service and its limits: [Supported services](docs/reference/supported-services.md).

## Add the dependency

The library is in the Maven repository of Monindo. Add the repository to the `pom.xml` of your project:

```xml
<repositories>
    <repository>
        <id>monindo</id>
        <url>https://maven.monindo.com</url>
    </repository>
</repositories>
```

Then add the dependency:

```xml
<dependency>
    <groupId>com.monindo.protocol</groupId>
    <artifactId>s7comm-server</artifactId>
    <version>0.2.0</version>
</dependency>
```

With Gradle:

```kotlin
repositories {
    mavenCentral()
    maven("https://maven.monindo.com")
}

dependencies {
    implementation("com.monindo.protocol:s7comm-server:0.2.0")
}
```

The server brings s7comm-common with it.

## Quick start

```java
S7Memory memory = S7Memory.builder().dataBlock(1, 256).build();
try (S7Server server = S7Server.builder(new InetSocketAddress("192.0.2.20", 102)).memory(memory).build()) {
    server.start();
    memory.set("DB1.DBD4:REAL", S7Value.real(12.5f));
    Thread.currentThread().join();
}
```

Clients expect TCP port 102. Many systems let only privileged programs open a port under 1024.

## Documentation

| You want to | Read |
|---|---|
| Start from zero | [Run your first server](docs/tutorials/first-server.md) |
| Allow writes, the clock, stop and start | [Allow changes](docs/how-to/allow-changes.md) |
| Decide each write in your code | [Decide writes](docs/how-to/decide-writes.md) |
| Serve variables with names | [Serve names](docs/how-to/serve-names.md) |
| Solve a problem | [Troubleshoot](docs/how-to/troubleshoot.md) |
| Check a client library | [Compatibility](docs/reference/compatibility.md) |
| See every public class and method | [Javadoc](https://maven.monindo.com/com/monindo/protocol/s7comm-server/0.2.0/javadoc/index.html) |
| See every page | [Documentation](docs/README.md) |
| See what changed in each version | [Changelog](CHANGELOG.md) |

## Tested with

The server was tested in containers on an isolated network, against third-party projects. No physical panel or CPU was
tested.

- Classic S7: Snap7, python-snap7, S7netPlus, nodeS7, rust7, Apache PLC4X, pyS7, Moka7, gos7 and s7connector.
- S7comm-plus: s7commplus-python, s7commplus-go and s7commplus-java.

The results are in the [compatibility matrix](docs/reference/compatibility.md).

## Build

To build the library from the sources, you need JDK 21 or later and Maven 3.9 or later. Clone `s7comm-java-common`,
`s7comm-java-client` and `s7comm-java-server` into the same parent directory. Build them in that order. In each
repository, run:

```bash
mvn -B install
```

## Security

Classic S7 has no encryption and no authentication: read [Security](docs/explanation/security.md). `S7PlusServer`
uses TLS, with a password if you want one. The server refuses every write, clock setting, stop and start until the
application allows it, and it limits connections, time and memory. Put your devices in a protected network zone, and
do not expose port 102 to an office network or to the Internet. The project does not claim IEC 62443 compliance or
certification.

To report a vulnerability, read [SECURITY.md](SECURITY.md). To report a bug or ask for a feature, read
[CONTRIBUTING.md](CONTRIBUTING.md).

## SBOM and signatures

Each release in the Maven repository has an SBOM, in the CycloneDX format. It lists the library and its dependencies,
with their versions and licences. Read the
[SBOM of the latest release](https://maven.monindo.com/com/monindo/protocol/s7comm-server/0.2.0/s7comm-server-0.2.0-cyclonedx.json).

Monindo signs each file of a release with its release key. The signature of a file is the file with `.asc` added to
its name, in the same folder. The release key:

- User ID: `Monindo <dev@monindo.com>`
- Fingerprint: `9B89 50E0 AE27 1249 B236  D753 7F60 8781 D422 5E28`

To verify the jar of the latest release, download the jar and its signature, get the key from a key server, then
verify the signature:

```bash
URL=https://maven.monindo.com/com/monindo/protocol/s7comm-server/0.2.0
curl -fsSLO "$URL/s7comm-server-0.2.0.jar"
curl -fsSLO "$URL/s7comm-server-0.2.0.jar.asc"
gpg --keyserver hkps://keys.openpgp.org --recv-keys 9B8950E0AE271249B236D7537F608781D4225E28
gpg --verify s7comm-server-0.2.0.jar.asc s7comm-server-0.2.0.jar
```

gpg must print `Good signature from "Monindo <dev@monindo.com>"`. If it warns that the key is not certified, make
sure that the fingerprint that it prints is the fingerprint above.

## Monindo protocol libraries

Monindo publishes open-source Java libraries and command-line tools for building and industrial automation protocols.
They share one design: Java 21 or later, no third-party runtime dependency in the core libraries, network writes
refused by a server until the application allows them, and tests against independent third-party implementations.

| Protocol | Shared layer | Client | Server | Command line | Other |
|---|---|---|---|---|---|
| BACnet | [bacnet-java-common](https://github.com/monindo/bacnet-java-common) | [bacnet-java-client](https://github.com/monindo/bacnet-java-client) | [bacnet-java-server](https://github.com/monindo/bacnet-java-server) | [bacnet-cli](https://github.com/monindo/bacnet-cli) (`bacnet`) | |
| EtherNet/IP and CIP | [ethip-java-common](https://github.com/monindo/ethip-java-common) | [ethip-java-client](https://github.com/monindo/ethip-java-client) | [ethip-java-server](https://github.com/monindo/ethip-java-server) | [ethip-cli](https://github.com/monindo/ethip-cli) (`ethip`) | |
| Modbus | [modbus-java-common](https://github.com/monindo/modbus-java-common) | [modbus-java-client](https://github.com/monindo/modbus-java-client) | [modbus-java-server](https://github.com/monindo/modbus-java-server) | [modbus-cli](https://github.com/monindo/modbus-cli) (`modbus`) | [modbus-java-serial](https://github.com/monindo/modbus-java-serial) (serial ports) |
| S7comm | [s7comm-java-common](https://github.com/monindo/s7comm-java-common) | [s7comm-java-client](https://github.com/monindo/s7comm-java-client) | [s7comm-java-server](https://github.com/monindo/s7comm-java-server) | [s7comm-cli](https://github.com/monindo/s7comm-cli) (`s7`) | |

## Licence

AGPL-3.0-only. See [LICENSE](LICENSE) and [NOTICE](NOTICE).

SIMATIC, S7, STEP 7, LOGO! and TIA Portal are trademarks of Siemens AG. This project is not affiliated with or endorsed
by Siemens AG and claims no conformance.
