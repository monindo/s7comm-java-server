package com.monindo.protocol.s7comm.server;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.monindo.protocol.s7comm.CpuState;
import com.monindo.protocol.s7comm.ReturnCode;
import com.monindo.protocol.s7comm.S7Address;
import com.monindo.protocol.s7comm.S7Data;
import com.monindo.protocol.s7comm.codec.Item;
import com.monindo.protocol.s7comm.codec.ModeTransitions;
import com.monindo.protocol.s7comm.codec.Pdu;
import com.monindo.protocol.s7comm.codec.Range;
import com.monindo.protocol.s7comm.codec.StatusLists;
import com.monindo.protocol.s7comm.codec.UserData;
import com.monindo.protocol.s7comm.codec.Variables;
import com.monindo.protocol.s7comm.diagnostics.DiagnosticEvent;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Function;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

@Timeout(30)
class RequestHandlerTest {

    private static final InetSocketAddress LOOPBACK = new InetSocketAddress(InetAddress.getLoopbackAddress(), 0);
    private final S7Memory memory = S7Memory.builder().dataBlock(1, 100).build();
    private final List<RequestEvent> events = new CopyOnWriteArrayList<>();
    private volatile Function<RequestEvent, CompletionStage<RequestDecision>> decide = e -> done(RequestDecision.proceed());
    private S7Server server;

    private static CompletionStage<RequestDecision> done(RequestDecision d) {
        return CompletableFuture.completedFuture(d);
    }

    private Wire open(AccessPolicy policy) throws IOException {
        server = S7Server.builder(LOOPBACK).memory(memory).policy(policy).requestHandler(e -> {
            events.add(e);
            return decide.apply(e);
        }, Duration.ofMillis(200)).build();
        server.start();
        return Wire.open(server.address());
    }

    @AfterEach
    void stop() {
        if (server != null) {
            server.close();
        }
    }

    private static Pdu read(String... addresses) {
        return Variables.read(List.of(addresses).stream().map(a -> Item.of(S7Address.parse(a))).toList());
    }

    private static Pdu write(String address, String octets) {
        return Variables.write(List.of(Item.of(S7Address.parse(address))), List.of(S7Data.ofHex(octets)));
    }

    private static List<ReturnCode> codes(Wire w, Pdu read) throws IOException {
        Pdu answer = w.ask(read);
        assertThat(answer.error()).isZero();
        return Variables.readResult(answer, Variables.items(read)).stream().map(d -> d.code()).toList();
    }

    @Test
    void theHandlerSeesEachRequest() throws IOException {
        try (Wire w = open(AccessPolicy.readOnly())) {
            assertThat(codes(w, read("DB1.DBX0.1", "DB1.DBD4:REAL", "T5"))).containsExactly(ReturnCode.SUCCESS,
                    ReturnCode.SUCCESS, ReturnCode.INVALID_ADDRESS);
            w.ask(write("DB1.DBB0", "01"));
            w.ask(Pdu.job(S7Data.ofHex("29000000000009505F50524F4752414D"), S7Data.empty()));
            w.ask(UserData.request(UserData.CPU, 1, StatusLists.request(0x424, 0)).pdu(0));
            assertThat(events).extracting(RequestEvent::kind).containsExactly(RequestEvent.Kind.READ,
                    RequestEvent.Kind.WRITE, RequestEvent.Kind.CONTROL, RequestEvent.Kind.OTHER);
            assertThat(events.get(0).addresses()).extracting(S7Address::toString).containsExactly("DB1.DBX0.1",
                    "DB1.DBB4:BYTE[4]", "T5");
            assertThat(events.get(3).addresses()).isEmpty();
            assertThat(server.statistics().count(DiagnosticEvent.Type.REQUEST)).isEqualTo(4);
        }
    }

    @Test
    void theHandlerRefusesAddressesButPermitsNothing() throws IOException {
        decide = e -> done(RequestDecision.codes(e.addresses().stream()
                .map(a -> a.start() == 4 ? ReturnCode.HARDWARE_FAULT : ReturnCode.SUCCESS).toList()));
        try (Wire w = open(AccessPolicy.builder().allowDataBlock(1).build())) {
            assertThat(codes(w, read("DB1.DBB0", "DB1.DBB4", "DB1.DBB200"))).containsExactly(ReturnCode.SUCCESS,
                    ReturnCode.HARDWARE_FAULT, ReturnCode.INVALID_ADDRESS);
            // The short form has a code for each range.
            List<Range> ranges = List.of(new Range(2, 1, 0), new Range(2, 1, 4));
            Pdu job = Variables.read(List.of(Item.ranges(ranges)));
            S7Data content = Variables.readResult(w.ask(job), Variables.items(job)).get(0).data();
            assertThat(Range.decode(ranges, content)).extracting(Range.Value::code).containsExactly(ReturnCode.SUCCESS,
                    ReturnCode.HARDWARE_FAULT);
            assertThat(Variables.writeResult(w.ask(write("DB1.DBB4", "07")), 1)).containsExactly(ReturnCode.HARDWARE_FAULT);
            assertThat(Variables.writeResult(w.ask(write("DB1.DBB5", "07")), 1)).containsExactly(ReturnCode.SUCCESS);
            assertThat(memory.get("DB1.DBB4").asLong()).isZero();
            assertThat(memory.get("DB1.DBB5").asLong()).isEqualTo(7);
        }
        server.close();
        try (Wire w = open(AccessPolicy.readOnly())) {
            assertThat(Variables.writeResult(w.ask(write("DB1.DBB6", "07")), 1)).containsExactly(ReturnCode.ACCESS_DENIED);
        }
    }

    @Test
    void anErrorASilenceAndAClose() throws IOException {
        try (Wire w = open(AccessPolicy.readOnly())) {
            decide = e -> done(RequestDecision.error(0x8104));
            assertThat(w.ask(read("DB1.DBB0")).error()).isEqualTo(0x8104);
            decide = e -> done(e.addresses().get(0).start() == 0 ? RequestDecision.silence() : RequestDecision.proceed());
            w.send(read("DB1.DBB0").withReference(1));
            assertThat(w.ask(read("DB1.DBB1").withReference(2)).reference()).isEqualTo(2);
            decide = e -> done(RequestDecision.close());
            assertThatThrownBy(() -> w.ask(read("DB1.DBB0"))).isInstanceOf(IOException.class);
        }
    }

    @Test
    void aHandlerThatFailsRefusesTheRequest() throws IOException {
        try (Wire w = open(AccessPolicy.readOnly())) {
            List<Function<RequestEvent, CompletionStage<RequestDecision>>> bad = List.of(e -> {
                throw new IllegalStateException("x");
            }, e -> CompletableFuture.failedFuture(new IllegalStateException("x")), e -> done(null),
                    e -> new CompletableFuture<>(), e -> done(RequestDecision.codes(List.of())));
            for (var b : bad) {
                decide = b;
                assertThat(w.ask(read("DB1.DBB0")).error()).isEqualTo(0x8302);
            }
            assertThat(server.statistics().count(DiagnosticEvent.Type.HANDLER_ERROR)).isGreaterThanOrEqualTo(5);
            decide = e -> done(RequestDecision.proceed());
            assertThat(codes(w, read("DB1.DBB0"))).containsExactly(ReturnCode.SUCCESS);
        }
        assertThatIllegalArgumentException().isThrownBy(() -> RequestDecision.error(0));
        assertThatIllegalArgumentException().isThrownBy(() -> RequestDecision.error(0x10000));
        assertThatIllegalArgumentException().isThrownBy(
                () -> S7Server.builder(LOOPBACK).requestHandler(e -> null, Duration.ZERO));
    }

    @Test
    void theRequestsThatWaitHaveABound() throws IOException {
        decide = e -> new CompletableFuture<>();
        try (Wire w = open(AccessPolicy.readOnly())) {
            int most = w.setup(8, 480).called();
            for (int i = 0; i <= most; i++) {
                w.send(read("DB1.DBB0").withReference(i + 1));
            }
            Pdu first = w.answer();
            assertThat(first.reference()).isEqualTo(most + 1); // The one too many is refused at once.
            assertThat(first.error()).isEqualTo(0x8302);
        }
    }

    @Test
    void aStateIsAnnounced() throws IOException {
        try (Wire w = open(AccessPolicy.readOnly()); Wire other = Wire.open(server.address())) {
            server.announce(CpuState.STOP);
            for (Wire each : List.of(w, other)) {
                Pdu message = each.answer();
                assertThat(UserData.isModeTransition(message)).isTrue();
                assertThat(ModeTransitions.decode(message)).isEqualTo(CpuState.STOP);
            }
            assertThat(server.state()).isEqualTo(CpuState.STOP);
            assertThatIllegalArgumentException().isThrownBy(() -> server.announce(CpuState.UNKNOWN));
        }
        S7Server closed = S7Server.builder(LOOPBACK).build();
        closed.announce(CpuState.HOLD); // Before the start: only the state.
        assertThat(closed.state()).isEqualTo(CpuState.HOLD);
        closed.close();
    }
}
