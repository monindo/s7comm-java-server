package com.monindo.protocol.s7comm.server.docs.examples;

import static org.assertj.core.api.Assertions.assertThat;

import com.monindo.protocol.s7comm.CpuIdentity;
import com.monindo.protocol.s7comm.CpuState;
import com.monindo.protocol.s7comm.ReturnCode;
import com.monindo.protocol.s7comm.S7Address;
import com.monindo.protocol.s7comm.S7Area;
import com.monindo.protocol.s7comm.S7Data;
import com.monindo.protocol.s7comm.S7Type;
import com.monindo.protocol.s7comm.S7Value;
import com.monindo.protocol.s7comm.SessionSecurity;
import com.monindo.protocol.s7comm.codec.Item;
import com.monindo.protocol.s7comm.codec.Variables;
import com.monindo.protocol.s7comm.diagnostics.DiagnosticEvent;
import com.monindo.protocol.s7comm.server.AccessPolicy;
import com.monindo.protocol.s7comm.server.IpNetwork;
import com.monindo.protocol.s7comm.server.RequestDecision;
import com.monindo.protocol.s7comm.server.RequestHandler;
import com.monindo.protocol.s7comm.server.S7Memory;
import com.monindo.protocol.s7comm.server.S7Server;
import com.monindo.protocol.s7comm.server.Wire;
import com.monindo.protocol.s7comm.server.WriteHandler;
import com.monindo.protocol.s7comm.server.plus.S7PlusServer;
import com.monindo.protocol.s7comm.server.plus.SymbolMemory;
import com.monindo.protocol.s7comm.server.plus.SymbolWriteHandler;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

/** The code of README.md and of docs/. The methods that name a real address compile only. */
class DocsExample {

    private final InetSocketAddress address = new InetSocketAddress(InetAddress.getLoopbackAddress(), 0);

    void readme() throws IOException, InterruptedException {
        S7Memory memory = S7Memory.builder().dataBlock(1, 256).build();
        try (S7Server server = S7Server.builder(new InetSocketAddress("192.0.2.20", 102)).memory(memory).build()) {
            server.start();
            memory.set("DB1.DBD4:REAL", S7Value.real(12.5f));
            Thread.currentThread().join();
        }
    }

    private S7Server tutorial(S7Memory memory) throws IOException {
        AccessPolicy policy = AccessPolicy.builder().allowDataBlock(2).build();
        S7Server server = S7Server.builder(address)
                .memory(memory)
                .policy(policy)
                .onWrite(event -> System.out.println(event.client() + " wrote " + event.address()))
                .build();
        server.start();
        System.out.println("listening on " + server.address());
        return server;
    }

    private S7Server changes(S7Memory memory) throws IOException {
        AccessPolicy policy = AccessPolicy.builder()
                .allowDataBlock(2)
                .allowArea(S7Area.MARKERS)
                .allowClock()
                .allowControl()
                .build();
        S7Server server = S7Server.builder(address)
                .memory(memory)
                .policy(policy)
                .allowPeers(new IpNetwork(InetAddress.getByName("127.0.0.0"), 8))
                .onStateChange(state -> System.out.println(state == CpuState.STOP ? "stopped" : "started"))
                .build();
        return server;
    }

    private S7Server decide(S7Memory memory) {
        S7Address setpoint = S7Address.parse("DB2.DBW0:INT");
        WriteHandler handler = event -> {
            if (!event.touches(setpoint)) {
                return CompletableFuture.completedFuture(ReturnCode.SUCCESS);
            }
            return sendToDevice(event.data()).thenApply(ok -> ok ? ReturnCode.SUCCESS : ReturnCode.HARDWARE_FAULT);
        };
        S7Server server = S7Server.builder(address)
                .memory(memory)
                .policy(AccessPolicy.builder().allowDataBlock(2).build())
                .writeHandler(handler, Duration.ofSeconds(1))
                .build();
        return server;
    }

    private S7Server faults(S7Memory memory) {
        RequestHandler handler = event -> CompletableFuture.completedFuture(switch (event.kind()) {
            case READ -> RequestDecision.codes(event.addresses().stream()
                    .map(a -> a.dataBlock() == 9 ? ReturnCode.NOT_FOUND : ReturnCode.SUCCESS).toList());
            case WRITE -> RequestDecision.error(0x8104);
            default -> RequestDecision.proceed();
        });
        S7Server server = S7Server.builder(address)
                .memory(memory)
                .requestHandler(handler, Duration.ofSeconds(1))
                .build();
        return server;
    }

    private S7PlusServer decide(InetSocketAddress bind, SymbolMemory memory) {
        SymbolWriteHandler handler = event -> {
            if (!event.name().equals("Tank.setpoint")) {
                return CompletableFuture.completedFuture(false);
            }
            return sendToDevice(event.value());
        };
        S7PlusServer server = S7PlusServer.builder(bind)
                .memory(memory)
                .policy(AccessPolicy.builder().allowDataBlock(1).build())
                .writeHandler(handler, Duration.ofSeconds(1))
                .build();
        return server;
    }

    private static CompletableFuture<Boolean> sendToDevice(S7Value value) {
        return CompletableFuture.completedFuture(value.asDouble() < 100);
    }

    private S7PlusServer keep(InetSocketAddress bind, Path file, char[] password) throws IOException, GeneralSecurityException {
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
        return server;
    }

    void reports() throws IOException {
        S7Server server = S7Server.builder(address)
                .anomalyReports(true)
                .build();
        server.close();
    }

    private S7Server observe(S7Memory memory) {
        S7Server server = S7Server.builder(address)
                .memory(memory)
                .diagnostics(event -> System.out.println(event.type() + " " + event.peer() + " " + event.detail()))
                .build();
        System.out.println(server.statistics().count(DiagnosticEvent.Type.SECURITY_REFUSED) + " refusals");
        return server;
    }

    private static CompletableFuture<Boolean> sendToDevice(S7Data data) {
        return CompletableFuture.supplyAsync(() -> data.length() == 2,
                CompletableFuture.delayedExecutor(20, TimeUnit.MILLISECONDS));
    }

    private static ReturnCode write(S7Server server, String to, S7Data octets) throws IOException {
        try (Wire w = Wire.open(server.address())) {
            return Variables.writeResult(w.ask(Variables.write(List.of(Item.of(S7Address.parse(to))), List.of(octets))),
                    1).get(0);
        }
    }

    void anotherProgram(S7PlusServer server, SymbolMemory newMemory) {
        server.load(newMemory);
    }

    S7PlusServer names(InetSocketAddress bind, char[] password) throws IOException {
        SymbolMemory memory = SymbolMemory.builder()
                .dataBlock(1, "Tank", tank -> tank
                        .variable("level", S7Type.REAL)
                        .array("counts", S7Type.INT, 1, 10))
                .build();
        memory.set("Tank.level", S7Value.real(12.5f));
        S7PlusServer server = S7PlusServer.builder(bind)
                .memory(memory)
                .identity(new CpuIdentity("6ES7 512-1CK01-0AB0", "2.9.0", "", "tank server", "", "", ""))
                .policy(AccessPolicy.builder().allowDataBlock(1).build())
                .password(password)
                .build();
        server.start();
        System.out.println("certificate " + server.certificateSha256());
        return server;
    }

    S7PlusServer older(InetSocketAddress bind, SymbolMemory memory) {
        S7PlusServer server = S7PlusServer.builder(bind)
                .memory(memory)
                .weakestSecurity(SessionSecurity.SESSION_KEY)
                .build();
        System.out.println("public key " + server.cpuPublicKey());
        return server;
    }

    @Test
    void theServerWithNamesRuns() throws Exception {
        try (S7PlusServer server = names(new InetSocketAddress(java.net.InetAddress.getLoopbackAddress(), 0),
                "secret".toCharArray())) {
            assertThat(server.address().getPort()).isPositive();
        }
    }

    @Test
    void theExamplesRun() throws Exception {
        S7Memory memory = S7Memory.builder().dataBlock(1, 256).dataBlock(2, 16).area(S7Area.MARKERS, 16).build();
        memory.set("DB1.DBD4:REAL", S7Value.real(12.5f));
        S7Value setpoint = memory.get("DB2.DBW0:INT");
        assertThat(setpoint).isEqualTo(S7Value.of(S7Type.INT, 0));
        S7Data octets = S7Data.ofHex("05dc");
        try (S7Server server = tutorial(memory)) {
            assertThat(write(server, "DB2.DBW0", octets)).isEqualTo(ReturnCode.SUCCESS);
            assertThat(write(server, "DB1.DBW0", octets)).isEqualTo(ReturnCode.ACCESS_DENIED);
        }
        assertThat(memory.get("DB2.DBW0:INT").asLong()).isEqualTo(1_500);
        try (S7Server server = changes(memory)) {
            server.start();
            assertThat(write(server, "MW0", octets)).isEqualTo(ReturnCode.SUCCESS);
        }
        try (S7Server server = decide(memory)) {
            server.start();
            assertThat(write(server, "DB2.DBW0", octets)).isEqualTo(ReturnCode.SUCCESS);
        }
        observe(memory).close();
    }
}
