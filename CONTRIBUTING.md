# Build s7comm-java-server and report issues

## Build from source

You need JDK 21 or later and Maven 3.9 or later.

1. Clone `s7comm-java-common`, `s7comm-java-client` and `s7comm-java-server` into the same parent directory.
2. In `s7comm-java-common`, run `mvn -B install`.
3. In `s7comm-java-server`, run `mvn -B install`.

The build compiles the code, runs the tests, measures the test coverage and runs SpotBugs. A failure in one of
these steps stops the build.

## Run the tests

Run `mvn -B verify` in the repository.

- The tests do not need a network. They use the loopback interface only.
- The test data is in the test directories. Do not edit these files: the next release replaces them.
- Some tests check project records that are not part of the source release. The build reports them as skipped.

## Report a bug or ask for a feature

Open an issue in the GitHub repository. For a bug, give:

1. The version of the library and of Java.
2. What you did, what you expected and what happened.
3. The device or software at the other end, and a packet capture if you have one. Remove site data, such as
   addresses and process values.

When the other end does not follow the protocol, turn on `anomalyReports(true)` and use the issue form "Protocol
anomaly". The library writes a line that holds the message, without values and passwords. Read
[report a protocol anomaly](docs/how-to/report-a-protocol-anomaly.md).

For a vulnerability, do not open an issue. Read [SECURITY.md](SECURITY.md).

## Code contributions

The project does not accept code contributions. Pull requests are closed without a review. Describe the problem or
the feature in an issue instead.
