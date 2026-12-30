package com.monindo.protocol.s7comm.server.plus;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.monindo.protocol.s7comm.CpuIdentity;
import com.monindo.protocol.s7comm.CpuState;
import com.monindo.protocol.s7comm.S7Area;
import com.monindo.protocol.s7comm.S7Data;
import com.monindo.protocol.s7comm.S7Type;
import com.monindo.protocol.s7comm.S7Value;
import com.monindo.protocol.s7comm.SessionSecurity;
import com.monindo.protocol.s7comm.codec.Reader;
import com.monindo.protocol.s7comm.diagnostics.DiagnosticEvent;
import com.monindo.protocol.s7comm.kb.Requirement;
import com.monindo.protocol.s7comm.plus.CpuKey;
import com.monindo.protocol.s7comm.plus.CpuKeyPair;
import com.monindo.protocol.s7comm.plus.Identification;
import com.monindo.protocol.s7comm.plus.Ids;
import com.monindo.protocol.s7comm.plus.ItemAddress;
import com.monindo.protocol.s7comm.plus.Legitimation;
import com.monindo.protocol.s7comm.plus.Notification;
import com.monindo.protocol.s7comm.plus.PlusFrames;
import com.monindo.protocol.s7comm.plus.PlusMessage;
import com.monindo.protocol.s7comm.plus.PlusObject;
import com.monindo.protocol.s7comm.plus.PlusRequests;
import com.monindo.protocol.s7comm.plus.PlusTypes;
import com.monindo.protocol.s7comm.plus.PlusValue;
import com.monindo.protocol.s7comm.plus.ReturnValue;
import com.monindo.protocol.s7comm.plus.SessionKeys;
import com.monindo.protocol.s7comm.plus.SymbolChecksum;
import com.monindo.protocol.s7comm.plus.Vlq;
import com.monindo.protocol.s7comm.server.AccessPolicy;
import com.monindo.protocol.s7comm.server.IpNetwork;
import com.monindo.protocol.s7comm.server.ServerLimits;
import com.monindo.protocol.s7comm.wire.PlusWire;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.security.KeyStore;
import java.security.cert.X509Certificate;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/** The S7comm-plus server against a client that sends what the test gives. */
@Timeout(60)
class S7PlusServerTest {

    private static final char[] PASSWORD = "secret".toCharArray();
    private static final CpuIdentity CPU = new CpuIdentity("6ES7 512-1CK01-0AB0", "2.9.0", "", "", "", "S C-1", "");

    private final SymbolMemory memory = SymbolMemory.builder()
            .dataBlock(1, "Tank", b -> b.variable("level", S7Type.REAL).text("name", S7Type.STRING, 8)
                    .array("counts", S7Type.INT, 1, 3))
            .dataBlock(2, "Line 1", b -> b.structure("pump", s -> s.variable("on", S7Type.BOOL))
                    .structures("motor", s -> s.variable("speed", S7Type.INT), 1, 2, 0, 1)
                    .texts("labels", S7Type.WSTRING, 4, 0, 1))
            .tags(S7Area.MARKERS, b -> b.variable("Start", S7Type.BOOL))
            .tags(S7Area.INPUTS, b -> b.variable("Sensor", S7Type.INT))
            .tags(S7Area.OUTPUTS, b -> b.variable("Valve", S7Type.INT))
            .build();
    private final BlockingQueue<DiagnosticEvent> events = new LinkedBlockingQueue<>();
    private final BlockingQueue<SymbolWrite> writes = new LinkedBlockingQueue<>();
    private final BlockingQueue<CpuState> states = new LinkedBlockingQueue<>();
    private S7PlusServer server;

    private S7PlusServer.Builder builder() {
        return S7PlusServer.builder(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0)).memory(memory).identity(CPU)
                .diagnostics(events::add).onWrite(writes::add).onStateChange(states::add);
    }

    private PlusWire open(S7PlusServer.Builder b) throws IOException {
        serve(b);
        return PlusWire.open(server.address());
    }

    private void serve(S7PlusServer.Builder b) throws IOException {
        stop();
        server = b.build();
        server.start();
        server.start();
    }

    @AfterEach
    void stop() {
        if (server != null) {
            server.close();
            server.close();
        }
    }

    @Test
    @Requirement("SEC-LIFE-001")
    void aServerWhoseThreadEndedClosesWithoutAFailure() throws Exception {
        Thread.UncaughtExceptionHandler before = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler((thread, error) -> {
            // The test expects the error: it prints nothing.
        });
        try {
            java.util.concurrent.atomic.AtomicBoolean first = new java.util.concurrent.atomic.AtomicBoolean(true);
            // The callbacks run on the thread of the server, and the first one ends it.
            serve(builder().callbackExecutor(Runnable::run).diagnostics(e -> {
                events.add(e);
                if (first.getAndSet(false)) {
                    throw new StackOverflowError("test");
                }
            }));
            try (PlusWire w = PlusWire.open(server.address())) {
                event(DiagnosticEvent.Type.HANDLER_ERROR, "the I/O thread ended");
            } catch (IOException e) {
                event(DiagnosticEvent.Type.HANDLER_ERROR, "the I/O thread ended");
            }
            server.close();
        } finally {
            Thread.setDefaultUncaughtExceptionHandler(before);
        }
    }

    private static ItemAddress at(int block, long... ids) {
        return ItemAddress.of(Ids.DATA_BLOCK + block, java.util.Arrays.stream(ids).boxed().toList());
    }

    private static PlusRequests.Items read(PlusWire w, ItemAddress... items) throws IOException {
        return PlusRequests.items(w.ask(PlusRequests.read(List.of(items))), true);
    }

    private static PlusRequests.Items write(PlusWire w, ItemAddress item, PlusValue value) throws IOException {
        return PlusRequests.items(w.ask(PlusRequests.write(List.of(item), List.of(value))), false);
    }

    private static long result(S7Data body) {
        return Vlq.u64(new Reader(body));
    }

    private void event(DiagnosticEvent.Type type, String detail) throws InterruptedException {
        DiagnosticEvent e;
        do {
            e = events.poll(5, TimeUnit.SECONDS);
            assertThat(e).as(type + " " + detail).isNotNull();
        } while (e.type() != type || !e.detail().contains(detail));
    }

    @Test
    void describesItsVariables() throws Exception {
        try (PlusWire w = open(builder())) {
            PlusObject program = PlusRequests.explored(w.ask(PlusRequests.explore(Ids.PROGRAM, List.of(Ids.NAME))), "it").get(0);
            assertThat(program.children()).extracting(PlusObject::name).containsExactly("Tank", "Line 1");
            PlusValue type = read(w, at(1, 1)).values().get(1);
            PlusObject types = PlusRequests.explored(w.ask(PlusRequests.explore(Ids.TYPES, List.of())), "it").get(0);
            PlusObject tank = types.children().stream().filter(t -> t.relation() == type.asNumber()).findFirst().orElseThrow();
            assertThat(tank.members()).extracting(m -> m.name()).containsExactly("level", "name", "counts");
            assertThat(result(w.ask(PlusRequests.explore(99, List.of())))).isEqualTo(ReturnValue.NO_OBJECT);
            PlusRequests.Body unknown = new PlusRequests.Body(Ids.GET_LINK, S7Data.empty(), S7Data.ofHex("00000000"));
            PlusMessage a = w.ask(PlusFrames.V2, PlusMessage.FLAGS, unknown, 9);
            assertThat(a.function()).isEqualTo(Ids.ERROR);
            assertThat(result(a.body())).isEqualTo(ReturnValue.NO_OBJECT);
        }
    }

    @Test
    @Requirement({"REQ-PLUS-020", "REQ-PLUS-011"})
    void readsAndRefusesWritesByDefault() throws Exception {
        memory.set("Tank.level", S7Value.real(2.5f));
        try (PlusWire w = open(builder())) {
            PlusRequests.Items i = read(w, at(1, 9), at(1, 77), ItemAddress.octets(Ids.DATA_BLOCK + 1, 0, 2), at(9, 1));
            assertThat(PlusTypes.decode(S7Type.REAL, i.values().get(1)).asDouble()).isEqualTo(2.5);
            assertThat(i.errors()).containsOnlyKeys(2, 3, 4);
            assertThat(write(w, at(1, 9), PlusTypes.encode(S7Type.REAL, 0, S7Value.real(1))).errors().get(1).bits())
                    .isEqualTo(ReturnValue.DENIED);
            event(DiagnosticEvent.Type.SECURITY_REFUSED, "AccessPolicy.Builder allowDataBlock");
            for (long area : new long[] {Ids.MARKERS, Ids.INPUTS, Ids.OUTPUTS}) {
                PlusValue v = PlusValue.number(area == Ids.MARKERS ? PlusValue.BOOL : PlusValue.INT, 1);
                assertThat(write(w, ItemAddress.of(area, List.of(9L)), v).errors()).hasSize(1);
                event(DiagnosticEvent.Type.SECURITY_REFUSED, "allowArea");
            }
            assertThat(result(w.ask(PlusRequests.setAttribute(Ids.CPU_COMMON, Ids.CLOCK,
                    PlusValue.number(PlusValue.TIMESTAMP, 5))))).isEqualTo(ReturnValue.DENIED);
            event(DiagnosticEvent.Type.SECURITY_REFUSED, "allowClock");
            assertThat(result(w.ask(PlusRequests.setAttribute(Ids.CPU_UNIT, Ids.STATE_REQUEST,
                    PlusValue.number(PlusValue.DINT, 1))))).isEqualTo(ReturnValue.DENIED);
            event(DiagnosticEvent.Type.SECURITY_REFUSED, "allowControl");
            assertThat(server.state()).isEqualTo(CpuState.RUN);
            assertThat(memory.get("Tank.level").asDouble()).isEqualTo(2.5);
            assertThat(writes).isEmpty();
        }
    }

    @Test
    @Requirement({"REQ-PLUS-020", "REQ-PLUS-012"})
    void writesWhatThePolicyAllows() throws Exception {
        AccessPolicy policy = AccessPolicy.builder().allowDataBlock(1).allowClock().allowControl().build();
        try (PlusWire w = open(builder().policy(policy).clock(Clock.fixed(Instant.EPOCH, ZoneOffset.UTC)))) {
            assertThat(write(w, at(1, 11, 1), PlusValue.number(PlusValue.INT, -9)).errors()).isEmpty();
            assertThat(memory.get("Tank.counts").elements()).containsExactly(0L, -9L, 0L);
            SymbolWrite e = writes.poll(5, TimeUnit.SECONDS);
            assertThat(e.name()).isEqualTo("Tank.counts[2]");
            assertThat(e.value()).isEqualTo(S7Value.int16(-9));
            assertThat(e.client().getAddress().isLoopbackAddress()).isTrue();
            assertThat(write(w, at(1, 10), PlusTypes.encode(S7Type.STRING, 8, S7Value.of(S7Type.STRING, "oil"))).errors())
                    .isEmpty();
            // Without the octets after the text.
            assertThat(write(w, at(1, 10), PlusValue.octets(S7Data.ofHex("08024142"))).errors()).isEmpty();
            assertThat(memory.get("Tank.name").asText()).isEqualTo("AB");
            for (PlusValue wrong : List.of(PlusValue.octets(S7Data.ofHex("0902414200")), PlusValue.octets(S7Data.ofHex("08")),
                    PlusValue.octets(S7Data.ofHex("08".repeat(11))), PlusValue.octets(S7Data.ofHex("0809414200")),
                    PlusValue.number(PlusValue.INT, 1))) {
                assertThat(write(w, at(1, 10), wrong).errors().get(1).bits()).isEqualTo(ReturnValue.WRONG_TYPE);
            }
            assertThat(write(w, at(1, 99), PlusValue.number(PlusValue.INT, 1)).errors().get(1).bits())
                    .isEqualTo(ReturnValue.NO_VARIABLE);
            assertThat(write(w, at(2, 9, 9), PlusValue.number(PlusValue.BOOL, 1)).errors().get(1).bits())
                    .isEqualTo(ReturnValue.DENIED);
            assertThat(result(w.ask(PlusRequests.setAttribute(Ids.CPU_COMMON, Ids.CLOCK,
                    PlusValue.number(PlusValue.TIMESTAMP, 7_000_000_005L))))).isZero();
            assertThat(PlusRequests.attributeAnswer(w.ask(PlusRequests.attribute(Ids.CPU_COMMON, Ids.CLOCK)), "it").asNumber())
                    .isEqualTo(7_000_000_005L);
            assertThat(result(w.ask(PlusRequests.setAttribute(Ids.CPU_COMMON, Ids.CLOCK,
                    PlusValue.number(PlusValue.TIMESTAMP, -1))))).isEqualTo(ReturnValue.WRONG_TYPE);
            for (long request : new long[] {1, 3}) {
                assertThat(result(w.ask(PlusRequests.setAttribute(Ids.CPU_UNIT, Ids.STATE_REQUEST,
                        PlusValue.number(PlusValue.DINT, request))))).isZero();
                assertThat(states.poll(5, TimeUnit.SECONDS)).isEqualTo(request == 1 ? CpuState.STOP : CpuState.RUN);
            }
            assertThat(result(w.ask(PlusRequests.setAttribute(Ids.CPU_UNIT, Ids.STATE_REQUEST,
                    PlusValue.number(PlusValue.DINT, 2))))).isEqualTo(ReturnValue.WRONG_TYPE);
            server.state(CpuState.STOP);
            PlusObject unit = PlusRequests.explored(w.ask(PlusRequests.explore(Ids.CPU_UNIT, List.of())), "it").get(0);
            assertThat(unit.attributes().get(Ids.STATE).asStruct().members().get(Ids.STATE_MEMBER).asNumber()).isEqualTo(4);
            assertThat(Identification.decode(PlusRequests.attributeAnswer(
                    w.ask(PlusRequests.attribute(Ids.IDENTIFICATION, Ids.RECORD_0)), "it").asOctets())).isEqualTo(CPU);
            assertThat(result(w.ask(PlusRequests.attribute(1, 2)))).isEqualTo(ReturnValue.NO_OBJECT);
            assertThat(result(w.ask(PlusRequests.setAttribute(1, 2, PlusValue.number(PlusValue.INT, 1)))))
                    .isEqualTo(ReturnValue.NO_OBJECT);
        }
    }

    private static int number(PlusWire w, int element) throws IOException {
        return (int) read(w, at(1, 11, element)).values().get(1).asNumber();
    }

    @Test
    void theApplicationDecidesEachWrite() throws Exception {
        BlockingQueue<SymbolWrite> asked = new LinkedBlockingQueue<>();
        CompletableFuture<Boolean> late = new CompletableFuture<>();
        SymbolWriteHandler handler = e -> {
            asked.add(e);
            return switch ((int) e.value().asLong()) {
                case 1 -> CompletableFuture.completedFuture(true);
                case 2 -> CompletableFuture.completedFuture(false);
                case 3 -> CompletableFuture.failedFuture(new IOException("device"));
                case 4 -> throw new IllegalStateException("handler");
                case 5 -> CompletableFuture.completedFuture(null);
                case 6 -> CompletableFuture.supplyAsync(() -> true, CompletableFuture.delayedExecutor(50, TimeUnit.MILLISECONDS));
                default -> late;
            };
        };
        assertThatThrownBy(() -> builder().writeHandler(handler, Duration.ZERO)).isInstanceOf(IllegalArgumentException.class);
        AccessPolicy policy = AccessPolicy.builder().allowDataBlock(1).build();
        try (PlusWire w = open(builder().policy(policy).writeHandler(handler, Duration.ofMillis(400)))) {
            for (int n = 1; n <= 7; n++) {
                boolean stored = n == 1 || n == 6;
                var errors = write(w, at(1, 11, 0), PlusValue.number(PlusValue.INT, n)).errors();
                assertThat(errors).as("value " + n).hasSize(stored ? 0 : 1);
                assertThat(number(w, 0)).as("value " + n).isEqualTo(n < 6 ? 1 : 6);
                assertThat(asked.poll(5, TimeUnit.SECONDS).name()).isEqualTo("Tank.counts[1]");
            }
            event(DiagnosticEvent.Type.HANDLER_ERROR, "device");
            event(DiagnosticEvent.Type.HANDLER_ERROR, "handler");
            event(DiagnosticEvent.Type.HANDLER_ERROR, "no decision in time; see S7PlusServer.Builder writeHandler");
            late.complete(true);
            // Several values: each one has its own decision, and the policy and the type come first.
            PlusRequests.Items many = PlusRequests.items(w.ask(PlusRequests.write(
                    List.of(at(1, 11, 0), at(1, 11, 1), at(2, 9, 9), at(1, 9), at(1, 11, 2)),
                    List.of(PlusValue.number(PlusValue.INT, 2), PlusValue.number(PlusValue.INT, 1),
                            PlusValue.number(PlusValue.BOOL, 1), PlusValue.number(PlusValue.INT, 1),
                            PlusValue.number(PlusValue.INT, 6)))), false);
            assertThat(many.errors()).containsOnlyKeys(1, 3, 4);
            assertThat(memory.get("Tank.counts").elements()).containsExactly(6L, 1L, 6L);
            assertThat(asked).hasSize(3);
            assertThat(writes).extracting(SymbolWrite::name).startsWith("Tank.counts[1]", "Tank.counts[1]").hasSize(4);
        }
    }

    @Test
    void requestsWaitForTheDecisionInTheirOrder() throws Exception {
        CompletableFuture<Boolean> open = new CompletableFuture<>();
        BlockingQueue<SymbolWrite> asked = new LinkedBlockingQueue<>();
        AccessPolicy policy = AccessPolicy.builder().allowDataBlock(1).build();
        S7PlusServer.Builder b = builder().policy(policy).writeHandler(e -> {
            asked.add(e);
            return open;
        }, Duration.ofSeconds(8));
        try (PlusWire w = open(b)) {
            PlusRequests.Body first = PlusRequests.write(List.of(at(1, 11, 0)), List.of(PlusValue.number(PlusValue.INT, 1)));
            w.ask(PlusFrames.V2, PlusMessage.FLAGS | 0x40, first, 0);
            asked.poll(5, TimeUnit.SECONDS);
            CompletableFuture.delayedExecutor(200, TimeUnit.MILLISECONDS).execute(() -> open.complete(true));
            assertThat(number(w, 0)).isEqualTo(1); // The read came before the decision.
        }
        CompletableFuture<Boolean> never = new CompletableFuture<>();
        try (PlusWire w = open(builder().policy(policy).writeHandler(e -> never, Duration.ofSeconds(8)))) {
            PlusRequests.Body body = PlusRequests.write(List.of(at(1, 11, 0)), List.of(PlusValue.number(PlusValue.INT, 2)));
            for (int i = 0; i < ServerLimits.defaults().parallelJobs() + 2; i++) {
                w.ask(PlusFrames.V2, PlusMessage.FLAGS | 0x40, body, i);
            }
            event(DiagnosticEvent.Type.SECURITY_OVERLOAD, "see ServerLimits parallelJobs");
        }
        server.close();
        never.complete(true); // Nobody waits any more.
        assertThat(memory.get("Tank.counts").elements().get(0)).isEqualTo(1L);
    }

    @Test
    void aKeptCertificateStaysTheSame() throws Exception {
        KeyStore kept = S7PlusServer.selfSignedCertificate("192.0.2.1", PASSWORD);
        serve(builder().certificate(kept, PASSWORD));
        String first = server.certificateSha256();
        serve(builder().certificate(kept, PASSWORD));
        assertThat(server.certificateSha256()).isEqualTo(first);
        assertThatThrownBy(() -> S7PlusServer.selfSignedCertificate("a b", PASSWORD)).isInstanceOf(IllegalArgumentException.class);
    }

    private static PlusRequests.Body subscribe(PlusWire w, long cycle, int credit, ItemAddress... items) {
        List<PlusRequests.Reference> l = new java.util.ArrayList<>();
        for (ItemAddress a : items) {
            l.add(new PlusRequests.Reference(l.size() + 1L, a));
        }
        return PlusRequests.subscribe(w.container(), l, cycle, credit, 7);
    }

    private static Notification notification(PlusWire w, long id) throws IOException {
        PlusMessage m = PlusMessage.decode(w.message().data());
        assertThat(m.kind()).isEqualTo(PlusMessage.NOTIFICATION);
        assertThat(m.session()).isEqualTo(id);
        return Notification.decode(m.body());
    }

    @Test
    @Requirement({"REQ-PLUS-019", "REQ-PLUS-021"})
    void sendsChangesWhileTheClientGivesCredit() throws Exception {
        ServerLimits d = ServerLimits.defaults();
        ServerLimits one = new ServerLimits(d.connections(), d.connectionsPerPeer(), d.parallelJobs(), d.pduLength(), 1,
                d.handshakeTimeout(), d.idleTimeout(), d.partialTimeout());
        try (PlusWire w = open(builder().limits(one))) {
            long id = PlusRequests.created(w.ask(subscribe(w, 1, 2, at(1, 11, 0), at(1, 99))), false).ids().get(0);
            Notification first = notification(w, id);
            assertThat(first.values()).containsOnlyKeys(1L);
            assertThat(first.errors()).containsExactly(2L);
            assertThat(first.counter()).isEqualTo(7);
            memory.set("Tank.counts[1]", S7Value.int16(1));
            assertThat(notification(w, id).values().get(1L).asNumber()).isEqualTo(1);
            memory.set("Tank.counts[1]", S7Value.int16(2));
            assertThat(result(w.ask(subscribe(w, 100, 2, at(1, 9))))).isEqualTo(ReturnValue.TOO_MANY);
            event(DiagnosticEvent.Type.SECURITY_OVERLOAD, "ServerLimits subscriptions");
            Thread.sleep(200); // No credit: the change waits.
            w.ask(PlusFrames.V2, PlusMessage.FLAGS_SILENT, PlusRequests.setAttribute(id, Ids.CREDIT,
                    PlusValue.number(PlusValue.INT, 5)), 50);
            Notification late = notification(w, id);
            assertThat(late.tick()).isEqualTo(3);
            assertThat(late.values().get(1L).asNumber()).isEqualTo(2);
            assertThat(result(w.ask(PlusRequests.delete(id)))).isZero();
            assertThat(result(w.ask(PlusRequests.delete(id)))).isEqualTo(ReturnValue.NO_OBJECT);
            PlusRequests.Body other = PlusRequests.subscribe(5, List.of(), 100, 1, 1);
            assertThat(result(w.ask(other))).isEqualTo(ReturnValue.NO_OBJECT);
        }
    }

    private static long password(PlusWire w, long attribute, PlusValue answer) throws IOException {
        return result(w.ask(PlusRequests.setAttribute(w.session(), attribute, answer)));
    }

    private static S7Data challenge(PlusWire w) throws IOException {
        return PlusRequests.attributeAnswer(w.ask(PlusRequests.attribute(w.session(), Ids.CHALLENGE)), "it").asOctets();
    }

    @Test
    void nothingWithoutThePassword() throws Exception {
        try (PlusWire w = open(builder().password(PASSWORD).policy(AccessPolicy.builder().allowDataBlock(1).build()))) {
            PlusRequests.Body level = PlusRequests.attribute(w.session(), Ids.PROTECTION);
            assertThat(PlusRequests.attributeAnswer(w.ask(level), "it").asNumber()).isEqualTo(4);
            for (PlusRequests.Body b : List.of(PlusRequests.explore(3, List.of()), PlusRequests.read(List.of(at(1, 9))),
                    PlusRequests.write(List.of(at(1, 11, 0)), List.of(PlusValue.number(PlusValue.INT, 1))),
                    subscribe(w, 100, 1, at(1, 9)), PlusRequests.attribute(Ids.CPU_COMMON, Ids.CLOCK),
                    PlusRequests.setAttribute(Ids.CPU_UNIT, Ids.STATE_REQUEST, PlusValue.number(PlusValue.DINT, 1)))) {
                assertThat(result(w.ask(b))).isEqualTo(ReturnValue.DENIED);
            }
            S7Data challenge = challenge(w);
            assertThat(challenge.length()).isEqualTo(20);
            PlusValue right = PlusValue.octets(Legitimation.legacy(PASSWORD, challenge));
            assertThat(password(w, Ids.LEGACY_ANSWER, right)).isZero();
            assertThat(PlusRequests.attributeAnswer(w.ask(level), "it").asNumber()).isZero();
            assertThat(read(w, at(1, 9)).values()).hasSize(1);
        }
    }

    @Test
    @Requirement({"REQ-PLUS-017", "REQ-PLUS-018"})
    void aChallengeIsGoodForOneAnswerAndThreeWrongOnesEndTheConnection() throws Exception {
        try (PlusWire w = open(builder().password(PASSWORD))) {
            S7Data challenge = challenge(w);
            PlusValue right = PlusValue.octets(Legitimation.legacy(PASSWORD, challenge));
            PlusValue wrong = PlusValue.octets(Legitimation.legacy("other".toCharArray(), challenge));
            assertThat(password(w, Ids.LEGACY_ANSWER, wrong)).isEqualTo(ReturnValue.WRONG_PASSWORD);
            assertThat(password(w, Ids.LEGACY_ANSWER, right)).isEqualTo(ReturnValue.WRONG_PASSWORD);
            challenge(w);
            assertThat(password(w, Ids.NEW_ANSWER, right)).isEqualTo(ReturnValue.WRONG_PASSWORD);
            challenge(w);
            assertThatThrownBy(() -> password(w, Ids.LEGACY_ANSWER, right)).isInstanceOf(IOException.class);
            event(DiagnosticEvent.Type.CONNECTION_CLOSED, "too many wrong passwords");
        }
    }

    @Test
    @Requirement("SEC-SECRET-001")
    void noEventHasThePassword() throws Exception {
        try (PlusWire w = open(builder().password(PASSWORD))) {
            assertThat(password(w, Ids.LEGACY_ANSWER, PlusValue.octets(Legitimation.legacy("other".toCharArray(),
                    challenge(w))))).isEqualTo(ReturnValue.WRONG_PASSWORD);
            assertThat(password(w, Ids.LEGACY_ANSWER, PlusValue.octets(Legitimation.legacy(PASSWORD, challenge(w))))).isZero();
        }
        server.close();
        assertThat(events).extracting(DiagnosticEvent::detail).anyMatch(d -> d.contains("wrong password"))
                .noneMatch(d -> d.contains("secret") || d.contains("other"));
        assertThat(server.toString()).doesNotContain("secret");
    }

    @Test
    void theNewFormOfThePasswordNeedsJava25() throws Exception {
        CpuIdentity recent = new CpuIdentity("6ES7 512-1CK01-0AB0", "3.1.0", "", "", "", "", "");
        S7PlusServer.Builder b = builder().identity(recent).credentials("operator", PASSWORD);
        if (Runtime.version().feature() < 25) {
            assertThatThrownBy(b::build).isInstanceOf(IllegalStateException.class).hasMessageContaining("Java 25");
            return;
        }
        try (PlusWire w = open(b)) {
            S7Data secret = w.tls().export(Legitimation.LABEL, Legitimation.SECRET);
            assertThat(password(w, Ids.NEW_ANSWER, PlusValue.blob(Legitimation.encrypted("operator", "no".toCharArray(),
                    challenge(w), secret)))).isEqualTo(ReturnValue.WRONG_PASSWORD);
            assertThat(password(w, Ids.NEW_ANSWER, PlusValue.blob(Legitimation.encrypted("operator", PASSWORD, challenge(w),
                    Legitimation.next(secret))))).isZero();
        }
    }

    @Test
    void settingsThatCannotWorkAreRefused() {
        CpuIdentity nobody = new CpuIdentity("", "0.0.0", "", "", "", "", "");
        assertThatThrownBy(() -> builder().identity(nobody).password(PASSWORD).build()).hasMessageContaining("identity");
        assertThatThrownBy(() -> builder().credentials("x", PASSWORD).build()).hasMessageContaining("no user name");
        assertThatThrownBy(() -> builder().password(new char[0])).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> builder().certificateName("a b")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> builder().identity(new CpuIdentity("a;b", "1.2.3", "", "", "", "", "")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> builder().identity(new CpuIdentity("a", "1.2", "", "", "", "", "")))
                .isInstanceOf(IllegalArgumentException.class);
        S7PlusServer s = builder().build();
        assertThatThrownBy(s::address).isInstanceOf(IllegalStateException.class);
        s.close();
        assertThatThrownBy(s::start).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void certificates() throws Exception {
        try (PlusWire w = open(builder().certificateName("127.0.0.1"))) {
            X509Certificate c = (X509Certificate) w.tls().session().getPeerCertificates()[0];
            c.verify(c.getPublicKey());
            c.checkValidity();
            assertThat(c.getSubjectX500Principal().getName()).isEqualTo("CN=127.0.0.1");
            assertThat(c.getSubjectAlternativeNames()).containsExactly(List.of(7, "127.0.0.1"));
            assertThat(server.certificateSha256()).isEqualTo(java.util.HexFormat.of().formatHex(
                    java.security.MessageDigest.getInstance("SHA-256").digest(c.getEncoded())));
        }
        try (PlusWire w = open(builder().certificate(PlusWire.keys(), PlusWire.keyPassword()))) {
            assertThat(w.tls().session().getPeerCertificates()[0]).isEqualTo(PlusWire.keys().getCertificate("cpu"));
        }
        KeyStore empty = KeyStore.getInstance("PKCS12");
        empty.load(null, null);
        assertThatThrownBy(() -> builder().certificate(empty, PASSWORD).build()).hasMessageContaining("no key");
    }

    @Test
    @Requirement({"REQ-PLUS-003", "REQ-PLUS-008", "REQ-PLUS-021", "REQ-PLUS-031"})
    void peersThatDoNotFollowTheProtocolAreClosed() throws Exception {
        serve(builder());
        try (PlusWire w = PlusWire.connect(server.address())) {
            w.octets(S7Data.ofHex("72010000"));
            assertThatThrownBy(w::receive).isInstanceOf(IOException.class);
            event(DiagnosticEvent.Type.SECURITY_MALFORMED, "before the connection request");
        }
        try (PlusWire w = PlusWire.connect(server.address())) {
            assertThatThrownBy(() -> w.cotp("\1\2")).isInstanceOf(IOException.class);
            event(DiagnosticEvent.Type.SECURITY_REFUSED, "S7Server");
        }
        try (PlusWire w = PlusWire.connect(server.address())) {
            w.cotp("SIMATIC-ROOT-ES");
            assertThatThrownBy(() -> w.ask(PlusFrames.V1, PlusMessage.FLAGS_CREATE, PlusRequests.createSession("x"), -1))
                    .isInstanceOf(IOException.class);
            event(DiagnosticEvent.Type.SECURITY_REFUSED, "weakestSecurity");
        }
        try (PlusWire w = PlusWire.connect(server.address())) {
            w.cotp("SIMATIC-ROOT-HMI");
            w.ask(PlusFrames.V1, PlusMessage.FLAGS_FIRST, PlusRequests.initSsl(), -1);
            w.octets(S7Data.ofHex("1603030004ffffffff"));
            assertThatThrownBy(() -> {
                while (true) {
                    w.receive();
                }
            }).isInstanceOf(IOException.class);
            event(DiagnosticEvent.Type.NETWORK_ERROR, "TLS failed");
        }
        try (PlusWire w = PlusWire.connect(server.address())) {
            w.cotp("SIMATIC-ROOT-HMI");
            w.ask(PlusFrames.V1, PlusMessage.FLAGS_FIRST, PlusRequests.initSsl(), -1);
            w.secure(PlusWire.engine(true));
            assertThatThrownBy(() -> w.ask(PlusRequests.read(List.of(at(1, 9))))).isInstanceOf(IOException.class);
            event(DiagnosticEvent.Type.SECURITY_MALFORMED, "before the session");
        }
        try (PlusWire w = PlusWire.open(server.address())) {
            assertThat(result(w.ask(new PlusRequests.Body(Ids.GET_MULTI, S7Data.ofHex("00000000"), S7Data.ofHex("7f7f")))))
                    .isEqualTo(ReturnValue.WRONG_TYPE);
            assertThat(read(w, at(1, 9)).values()).hasSize(1);
            w.send(PlusFrames.V2, new PlusMessage(PlusMessage.REQUEST, Ids.EXPLORE, 1, 12345, 0x34, S7Data.ofHex("00000003")));
            assertThatThrownBy(w::message).isInstanceOf(IOException.class);
            event(DiagnosticEvent.Type.SECURITY_MALFORMED, "another session");
        }
        try (PlusWire w = PlusWire.open(server.address())) {
            w.send(PlusFrames.V2, new PlusMessage(PlusMessage.REQUEST, Ids.DELETE_OBJECT, 1, w.session(), 0x34,
                    S7Data.ofHex("00000000")));
            assertThatThrownBy(w::message).isInstanceOf(IOException.class);
            event(DiagnosticEvent.Type.CONNECTION_CLOSED, "ended the session");
        }
        assertThat(server.statistics().count(DiagnosticEvent.Type.CONNECTION_OPENED)).isEqualTo(2);
    }

    @Test
    void onlyKnownHostsAndNotTooMany() throws Exception {
        serve(builder().allowPeers(new IpNetwork(InetAddress.getByName("10.0.0.0"), 8)));
        try (PlusWire w = PlusWire.connect(server.address())) {
            assertThatThrownBy(() -> w.cotp("SIMATIC-ROOT-HMI")).isInstanceOf(IOException.class);
        }
        event(DiagnosticEvent.Type.SECURITY_REFUSED, "S7PlusServer.Builder allowPeers");
        ServerLimits d = ServerLimits.defaults();
        serve(builder().limits(new ServerLimits(1, 1, 1, d.pduLength(), 1, Duration.ofMillis(300), d.idleTimeout(),
                d.partialTimeout())));
        try (PlusWire w = PlusWire.connect(server.address())) {
            w.cotp("SIMATIC-ROOT-HMI");
            assertThatThrownBy(w::receive).isInstanceOf(IOException.class);
            event(DiagnosticEvent.Type.SECURITY_REFUSED, "handshakeTimeout");
        }
    }

    @Test
    void memory() {
        memory.set("\"Line 1\".motor[2,1].speed", S7Value.int16(5));
        assertThat(memory.get("Line 1.motor[2,1].speed")).isEqualTo(S7Value.int16(5));
        assertThat(memory.get("Line 1.motor[2,0].speed")).isEqualTo(S7Value.int16(0));
        memory.set("Line 1.labels", S7Value.of(S7Type.WSTRING, "a", "\u00e9"));
        assertThat(memory.get("Line 1.labels[1]").asText()).isEqualTo("\u00e9");
        assertThatThrownBy(() -> memory.set("Line 1.labels[1]", S7Value.of(S7Type.WSTRING, "too long")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> memory.set("Tank.level", S7Value.int16(1))).hasMessageContaining("REAL");
        assertThatThrownBy(() -> memory.get("nothing")).isInstanceOf(IllegalArgumentException.class);
        SymbolMemory.Builder b = SymbolMemory.builder().dataBlock(1, "A", m -> m.variable("x", S7Type.INT));
        for (Runnable wrong : List.<Runnable>of(() -> b.dataBlock(1, "B", m -> {
        }), () -> b.dataBlock(2, "A", m -> {
        }), () -> b.dataBlock(0, "C", m -> {
        }), () -> b.dataBlock(3, "", m -> {
        }), () -> b.tags(S7Area.TIMERS, m -> {
        }), () -> b.dataBlock(3, "C", m -> m.variable("x", S7Type.INT).variable("x", S7Type.INT)),
                () -> b.dataBlock(3, "C", m -> m.variable("x", S7Type.STRING)),
                () -> b.dataBlock(3, "C", m -> m.text("x", S7Type.INT, 3)),
                () -> b.dataBlock(3, "C", m -> m.text("x", S7Type.STRING, 255)),
                () -> b.dataBlock(3, "C", m -> m.array("x", S7Type.INT)),
                () -> b.dataBlock(3, "C", m -> m.array("x", S7Type.INT, 3, 2)),
                () -> b.dataBlock(3, "C", m -> m.array("x", S7Type.INT, 0, 2_000_000)),
                () -> b.dataBlock(3, "C", m -> m.variable("x", S7Type.TIMER)))) {
            assertThatThrownBy(wrong::run).isInstanceOf(IllegalArgumentException.class);
        }
        SymbolMemory.Builder large = SymbolMemory.builder().dataBlock(1, "A",
                m -> m.array("x", S7Type.BYTE, 1, 1 << 20).variable("y", S7Type.BYTE));
        assertThatThrownBy(large::build).hasMessageContaining("1048576");
    }

    private void useful(PlusWire w) throws IOException {
        memory.set("Tank.level", S7Value.real(1));
        assertThat(read(w, at(1, 9)).values()).hasSize(1);
        assertThat(read(w, at(1, 99)).errors()).hasSize(1);
        assertThat(write(w, at(1, 9), PlusTypes.encode(S7Type.REAL, 0, S7Value.real(4))).errors()).isEmpty();
        assertThat(memory.get("Tank.level")).isEqualTo(S7Value.real(4));
        assertThat(PlusRequests.explored(w.ask(PlusRequests.explore(Ids.PROGRAM, List.of(Ids.NAME))), "it").get(0).children())
                .hasSize(2);
        assertThat(PlusRequests.attributeAnswer(w.ask(PlusRequests.attribute(Ids.CPU_COMMON, Ids.CLOCK)), "it").asNumber())
                .isPositive();
        long id = PlusRequests.created(w.ask(subscribe(w, 100, 5, at(1, 9))), false).ids().get(0);
        assertThat(PlusMessage.decode(w.message().open(w.key())).session()).isEqualTo(id);
        assertThat(result(w.ask(PlusRequests.delete(id)))).isZero();
    }

    @Test
    @Requirement({"REQ-PLUS-024", "REQ-PLUS-025"})
    void servesClientsWithASessionKey() throws Exception {
        for (String order : List.of("6ES7 512-1CK01-0AB0", "6ES7 215-1AG40-0XB0")) {
            serve(builder().identity(new CpuIdentity(order, "2.1.0", "", "", "", "", ""))
                    .weakestSecurity(SessionSecurity.SESSION_KEY).policy(AccessPolicy.builder().allowDataBlock(1).build()));
            CpuKey key = CpuKey.parse(server.cpuPublicKey());
            assertThat(key.family()).isEqualTo(order.contains("512") ? 0 : 1);
            try (PlusWire w = PlusWire.clear(server.address(), key)) {
                event(DiagnosticEvent.Type.CONNECTION_OPENED, "without TLS");
                assertThat(result(w.ask(PlusRequests.activate(w.session(), 9)))).isZero();
                useful(w);
                // A new key counts after the answer.
                SessionKeys.Sealed s = SessionKeys.seal(key, challenge(w), false);
                assertThat(result(w.ask(PlusRequests.setAttribute(w.session(), Ids.SECURITY, SessionKeys.structure(key, s)))))
                        .isZero();
                w.key(s.key());
                useful(w);
                assertThat(result(w.ask(PlusRequests.setAttribute(w.session(), Ids.SECURITY, SessionKeys.structure(key, s)))))
                        .isEqualTo(ReturnValue.WRONG_TYPE);
                w.key(null);
                assertThatThrownBy(() -> w.ask(PlusRequests.read(List.of(at(1, 9))))).isInstanceOf(IOException.class);
                event(DiagnosticEvent.Type.SECURITY_MALFORMED, "without a tag");
            }
        }
        // TLS is still there.
        try (PlusWire w = PlusWire.open(server.address())) {
            useful(w);
        }
    }

    @Test
    @Requirement({"REQ-PLUS-031"})
    void refusesWeakerSessionsThanTheSetting() throws Exception {
        serve(builder());
        assertThat(server.cpuPublicKey()).isEmpty();
        serve(builder().weakestSecurity(SessionSecurity.SESSION_KEY));
        assertThatThrownBy(() -> PlusWire.clear(server.address(), null)).isInstanceOf(IOException.class);
        event(DiagnosticEvent.Type.SECURITY_REFUSED, "weakestSecurity");
        assertThatThrownBy(() -> PlusWire.clear(server.address(), CpuKeyPair.generate(0).key())).isInstanceOf(IOException.class);
        event(DiagnosticEvent.Type.SECURITY_REFUSED, "cpuPublicKey");
        serve(builder().weakestSecurity(SessionSecurity.NONE).policy(AccessPolicy.builder().allowDataBlock(1).build()));
        try (PlusWire w = PlusWire.clear(server.address(), null)) {
            event(DiagnosticEvent.Type.CONNECTION_OPENED, "without any protection");
            useful(w);
            assertThat(result(w.ask(PlusRequests.sealedPassword(w.session(), S7Data.ofHex("00")))))
                    .isEqualTo(ReturnValue.NO_OBJECT);
        }
    }

    @Test
    void canRefuseTlsAsOldFirmware() throws Exception {
        assertThatThrownBy(() -> builder().offerTls(false).build()).hasMessageContaining("weakestSecurity");
        serve(builder().offerTls(false).weakestSecurity(SessionSecurity.SESSION_KEY));
        assertThatThrownBy(() -> PlusWire.open(server.address())).isInstanceOf(IOException.class);
        event(DiagnosticEvent.Type.SECURITY_REFUSED, "offerTls");
        try (PlusWire w = PlusWire.clear(server.address(), CpuKey.parse(server.cpuPublicKey()))) {
            assertThat(read(w, at(1, 9)).values()).hasSize(1);
        }
    }

    @Test
    void thePasswordInItsBox() throws Exception {
        S7PlusServer.Builder b = builder().identity(new CpuIdentity("6ES7 512-1CK01-0AB0", "2.1.0", "", "", "", "", ""))
                .password(PASSWORD);
        assertThatThrownBy(b::build).hasMessageContaining("weakestSecurity");
        serve(b.weakestSecurity(SessionSecurity.NONE));
        CpuKey key = CpuKey.parse(server.cpuPublicKey());
        try (PlusWire w = PlusWire.clear(server.address(), key)) {
            assertThat(result(w.ask(PlusRequests.read(List.of(at(1, 9)))))).isEqualTo(ReturnValue.DENIED);
            assertThat(result(w.ask(PlusRequests.sealedPassword(w.session(),
                    SessionKeys.password(key, "other".toCharArray(), challenge(w), w.key()))))).isEqualTo(ReturnValue.WRONG_PASSWORD);
            assertThat(result(w.ask(PlusRequests.sealedPassword(w.session(),
                    SessionKeys.password(key, PASSWORD, challenge(w), w.key()))))).isZero();
            assertThat(read(w, at(1, 9)).values()).hasSize(1);
        }
        try (PlusWire w = PlusWire.clear(server.address(), null)) {
            S7Data c = challenge(w);
            assertThat(password(w, Ids.LEGACY_ANSWER, PlusValue.octets(Legitimation.legacy(PASSWORD, c))))
                    .isEqualTo(ReturnValue.WRONG_PASSWORD);
            event(DiagnosticEvent.Type.SECURITY_REFUSED, "a password in a session without protection");
        }
    }

    private static SymbolMemory pair(boolean swapped, boolean checksums) {
        SymbolMemory.Builder b = SymbolMemory.builder().dataBlock(1, "Tank", m -> m.variable(swapped ? "spare" : "count", S7Type.INT)
                .variable(swapped ? "count" : "spare", S7Type.INT).array("list", S7Type.INT, 1, 3));
        SymbolMemory m = (checksums ? b : b.withoutChecksums()).build();
        m.set("Tank.count", S7Value.int16(1));
        m.set("Tank.spare", S7Value.int16(2));
        return m;
    }

    private static ItemAddress checked(PlusWire w, String name) throws IOException {
        PlusObject types = PlusRequests.explored(w.ask(PlusRequests.explore(Ids.TYPES, List.of())), "it").get(0);
        return types.children().stream().flatMap(t -> t.members().stream()).filter(m -> m.name().equals(name)).findFirst()
                .map(m -> at(1, m.id()).withCheck(SymbolChecksum.item(m.check()))).orElseThrow();
    }

    @Test
    @Requirement({"REQ-PLUS-032"})
    void givesChecksumsAndRefusesThoseOfAnotherVariable() throws Exception {
        AccessPolicy policy = AccessPolicy.builder().allowDataBlock(1).build();
        PlusValue nine = PlusValue.number(PlusValue.INT, 9);
        try (PlusWire w = open(builder().memory(pair(false, true)).policy(policy))) {
            PlusObject types = PlusRequests.explored(w.ask(PlusRequests.explore(Ids.TYPES, List.of())), "it").get(0);
            assertThat(types.children().stream().flatMap(t -> t.members().stream()))
                    .isNotEmpty().allMatch(m -> m.check() == SymbolChecksum.member(m.name(), m.dataType(), m.dimensions()));
            ItemAddress count = checked(w, "count");
            assertThat(count.check()).isNotZero();
            assertThat(read(w, count).values().get(1).asNumber()).isEqualTo(1);
            SymbolMemory next = pair(true, true);
            server.load(next);
            assertThat(read(w, count).errors().get(1).bits()).isEqualTo(ReturnValue.WRONG_CHECK);
            assertThat(write(w, count, nine).errors().get(1).bits()).isEqualTo(ReturnValue.WRONG_CHECK);
            assertThat(next.get("Tank.count").asLong()).isEqualTo(1);
            assertThat(next.get("Tank.spare").asLong()).isEqualTo(2);
            assertThat(writes).isEmpty();
            // Without a checksum, the address gives what is there now.
            assertThat(read(w, count.withCheck(0)).values().get(1).asNumber()).isEqualTo(2);
            // The rule for an element of an array is not known: its checksum is not looked at.
            assertThat(read(w, at(1, 11, 0).withCheck(5)).errors()).isEmpty();
            assertThat(write(w, checked(w, "count"), nine).errors()).isEmpty();
            assertThat(next.get("Tank.count").asLong()).isEqualTo(9);
        }
    }

    @Test
    void aMemoryWithoutChecksums() throws Exception {
        try (PlusWire w = open(builder().memory(pair(false, false)))) {
            assertThat(checked(w, "count").check()).isZero();
            assertThat(read(w, at(1, 9).withCheck(5)).values().get(1).asNumber()).isEqualTo(1);
        }
    }

    @Test
    void aWriteThatWaitsDoesNotGoIntoTheNextProgram() throws Exception {
        CompletableFuture<Boolean> decision = new CompletableFuture<>();
        CompletableFuture<Void> asked = new CompletableFuture<>();
        SymbolMemory first = pair(false, true);
        SymbolMemory next = pair(false, true);
        try (PlusWire w = open(builder().memory(first).policy(AccessPolicy.builder().allowDataBlock(1).build())
                .writeHandler(e -> {
                    asked.complete(null);
                    return decision;
                }, Duration.ofSeconds(20)))) {
            asked.thenRun(() -> {
                server.load(next);
                decision.complete(true);
            });
            assertThat(write(w, checked(w, "count"), PlusValue.number(PlusValue.INT, 9)).errors()).hasSize(1);
            assertThat(first.get("Tank.count").asLong()).isEqualTo(1);
            assertThat(next.get("Tank.count").asLong()).isEqualTo(1);
        }
    }

    @Test
    @Requirement({"SEC-RES-001", "SEC-LIFE-001"})
    void aSubscriptionThatWaitsForCreditKeepsOneTimerAndEndsWithItsConnection() throws Exception {
        try (PlusWire w = open(builder())) {
            // No credit yet: the first message waits, and each answer looks at the subscription again.
            long id = PlusRequests.created(w.ask(subscribe(w, 50, 0, at(1, 11, 0))), false).ids().get(0);
            for (int i = 0; i < 20; i++) {
                assertThat(read(w, at(1, 9)).values()).containsOnlyKeys(1);
            }
            assertThat(result(w.ask(PlusRequests.setAttribute(id, Ids.CREDIT, PlusValue.number(PlusValue.INT, 5))))).isZero();
            assertThat(notification(w, id).values()).containsOnlyKeys(1L);
        }
        event(DiagnosticEvent.Type.CONNECTION_CLOSED, "");
        events.clear();
        // A timer that outlived the connection would find the change, and fail without its subscription.
        memory.set("Tank.counts[1]", S7Value.int16(3));
        Thread.sleep(400);
        assertThat(events).noneMatch(e -> e.type() == DiagnosticEvent.Type.HANDLER_ERROR);
    }

    @Test
    void aSubscriptionGoesOnAfterANewProgram() throws Exception {
        try (PlusWire w = open(builder().memory(pair(false, true)))) {
            long id = PlusRequests.created(w.ask(subscribe(w, 50, 100, checked(w, "count"), at(1, 9))), false).ids().get(0);
            assertThat(notification(w, id).values()).containsOnlyKeys(1L, 2L);
            server.load(pair(true, true));
            // The address without a checksum gives the other variable, as in a read.
            Notification n = notification(w, id);
            assertThat(n.errors()).containsExactly(1L);
            assertThat(n.values()).containsOnlyKeys(2L);
            assertThat(n.values().get(2L).asNumber()).isEqualTo(2);
        }
    }
}
