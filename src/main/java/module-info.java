/**
 * The S7comm server: it makes the data of an application readable for the clients of SIMATIC S7 CPUs, such as operator
 * panels, SCADA systems and other CPUs. Use it for a gateway or for a simulator.
 *
 * <h2>Start here</h2>
 * {@link com.monindo.protocol.s7comm.server.S7Server} is the entry point, and
 * {@link com.monindo.protocol.s7comm.server.S7Memory} holds the data. This example serves one data block:
 * {@snippet id=quick-start :
 * S7Memory memory = S7Memory.builder().dataBlock(1, 256).build();
 * // @replace substring="Fake" replacement="S7Server" :
 * try (S7Server server = Fake.builder(new InetSocketAddress("192.0.2.10", 102)).memory(memory).build()) {
 *     server.start();
 *     memory.set("DB1.DBD4:REAL", S7Value.real(12.5f));
 *     work();
 * }
 * }
 *
 * <p>This module requires {@code com.monindo.protocol.s7comm.common} transitively. That module holds the addresses, the
 * values, the exceptions and the diagnostics that the server uses.
 *
 * <h2>What the server does and does not do</h2>
 * <ul>
 * <li>It opens no socket before {@code start()}, and binds only the address that the application gives.</li>
 * <li>It refuses every write, clock setting, stop and start until the application allows them with an
 *     {@link com.monindo.protocol.s7comm.server.AccessPolicy}.</li>
 * <li>It bounds the connections, the time and the memory that a client can use. The bounds are in
 *     {@link com.monindo.protocol.s7comm.server.ServerLimits}.</li>
 * <li>It holds no program: it does not give or take blocks.</li>
 * </ul>
 *
 * <p>S7comm does not authenticate clients or messages. Use the server on a network that only trusted hosts can reach.
 */
module com.monindo.protocol.s7comm.server {
    requires transitive com.monindo.protocol.s7comm.common;

    exports com.monindo.protocol.s7comm.server;
    exports com.monindo.protocol.s7comm.server.plus;
}
