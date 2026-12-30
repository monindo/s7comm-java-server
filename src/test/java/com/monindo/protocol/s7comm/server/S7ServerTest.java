package com.monindo.protocol.s7comm.server;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.monindo.protocol.s7comm.BlockEntry;
import com.monindo.protocol.s7comm.BlockType;
import com.monindo.protocol.s7comm.CpuIdentity;
import com.monindo.protocol.s7comm.CpuState;
import com.monindo.protocol.s7comm.ReturnCode;
import com.monindo.protocol.s7comm.S7Address;
import com.monindo.protocol.s7comm.S7Area;
import com.monindo.protocol.s7comm.S7Data;
import com.monindo.protocol.s7comm.S7Type;
import com.monindo.protocol.s7comm.S7Value;
import com.monindo.protocol.s7comm.SystemStatusList;
import com.monindo.protocol.s7comm.codec.Bcd;
import com.monindo.protocol.s7comm.codec.Blocks;
import com.monindo.protocol.s7comm.codec.Control;
import com.monindo.protocol.s7comm.codec.Cotp;
import com.monindo.protocol.s7comm.codec.DataItem;
import com.monindo.protocol.s7comm.codec.Item;
import com.monindo.protocol.s7comm.codec.Pdu;
import com.monindo.protocol.s7comm.codec.Setup;
import com.monindo.protocol.s7comm.codec.StatusLists;
import com.monindo.protocol.s7comm.codec.UserData;
import com.monindo.protocol.s7comm.codec.Variables;
import com.monindo.protocol.s7comm.codec.Writer;
import com.monindo.protocol.s7comm.diagnostics.DiagnosticEvent;
import com.monindo.protocol.s7comm.kb.Kb;
import com.monindo.protocol.s7comm.kb.MiniJson;
import com.monindo.protocol.s7comm.kb.Requirement;
import java.io.IOException;
import java.net.BindException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Random;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

@Timeout(60)
class S7ServerTest {

    private static final InetSocketAddress LOOPBACK = new InetSocketAddress(InetAddress.getLoopbackAddress(), 0);
    private final S7Memory memory = S7Memory.builder().dataBlock(1, 1_000).dataBlock(300, 65_536)
            .area(S7Area.MARKERS, 256).area(S7Area.INPUTS, 16).area(S7Area.OUTPUTS, 16).timers(10).counters(10).build();
    private final List<DiagnosticEvent> events = new CopyOnWriteArrayList<>();
    private S7Server server;

    private S7Server.Builder builder() {
        return S7Server.builder(LOOPBACK).memory(memory).diagnostics(events::add);
    }

    private Wire open(S7Server.Builder b) throws IOException {
        server = b.build();
        server.start();
        return Wire.open(server.address());
    }

    @AfterEach
    void stop() {
        if (server != null) {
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
            server = builder().callbackExecutor(Runnable::run).diagnostics(e -> {
                events.add(e);
                if (first.getAndSet(false)) {
                    throw new StackOverflowError("test");
                }
            }).build();
            server.start();
            try (Wire w = Wire.open(server.address())) {
                awaitEvent("the I/O thread ended");
            } catch (IOException e) {
                awaitEvent("the I/O thread ended");
            }
            server.close();
            assertThatThrownBy(() -> new Wire(server.address()).close()).isInstanceOf(IOException.class);
        } finally {
            Thread.setDefaultUncaughtExceptionHandler(before);
        }
    }

    private static Item item(String address) {
        return Item.of(S7Address.parse(address));
    }

    private static List<DataItem> read(Wire w, String... addresses) throws IOException {
        List<Item> items = java.util.Arrays.stream(addresses).map(S7ServerTest::item).toList();
        return Variables.readResult(w.ask(Variables.read(items).withReference(9)), items);
    }

    private static List<ReturnCode> write(Wire w, String address, String hex) throws IOException {
        return Variables.writeResult(w.ask(Variables.write(List.of(item(address)), List.of(S7Data.ofHex(hex)))), 1);
    }

    private void awaitEvent(String detail) throws InterruptedException {
        for (int i = 0; i < 500 && events.stream().noneMatch(e -> e.detail().contains(detail)); i++) {
            Thread.sleep(10);
        }
        assertThat(events).anyMatch(e -> e.detail().contains(detail));
    }

    @Test
    @Requirement({"REQ-COTP-002", "REQ-COTP-003", "REQ-COTP-005", "REQ-COTP-006", "REQ-COTP-007", "REQ-SET-002",
            "REQ-SET-003", "REQ-SET-006"})
    void connectionAndNegotiation() throws Exception {
        server = builder().build();
        assertThatThrownBy(server::address).isInstanceOf(IllegalStateException.class);
        server.start();
        server.start();
        try (Wire w = new Wire(server.address())) {
            assertThat(w.connect(13)).isEqualTo(new Cotp.Connect(true, 0x1234, 1, 10, S7Data.ofHex("0100"),
                    S7Data.ofHex("0102")));
            assertThat(w.setup(100, 9_000)).isEqualTo(new Setup(8, 8, 480));
            w.tpdu(S7Data.ofHex("02f000")); // An empty TPDU without the end mark.
            assertThat(w.setup(0, 240)).isEqualTo(new Setup(1, 1, 240));
            assertThat(read(w, "DB1.DBB0:BYTE[222]").get(0).data().length()).isEqualTo(222);
        }
        try (Wire w = new Wire(server.address())) {
            assertThat(w.connect(7).tpduSize()).isEqualTo(7);
            w.setup(1, 480);
            w.send(Variables.read(List.of(item("DB1.DBB0:BYTE[300]"))));
            Cotp.Data first = (Cotp.Data) w.receive();
            assertThat(first.last()).isFalse();
            assertThat(first.content().length()).isEqualTo(125);
        }
        try (Wire w = new Wire(server.address())) {
            assertThat(w.connect(0).tpduSize()).isZero();
        }
    }

    @Test
    @Requirement({"REQ-READ-002", "REQ-READ-003", "REQ-READ-004", "REQ-READ-005", "REQ-READ-008", "REQ-READ-009",
            "REQ-RC-001", "REQ-RC-002", "REQ-ITEM-002", "REQ-ITEM-003", "REQ-ITEM-004", "REQ-ERR-004", "REQ-PDU-003"})
    void reads() throws Exception {
        memory.set("DB1.DBD4:REAL", S7Value.real(12.5f));
        memory.set("DB1.DBX0.3", S7Value.bool(true));
        memory.set("T3", S7Value.of(S7Type.TIMER, Duration.ofMillis(250)));
        try (Wire w = open(builder())) {
            assertThat(read(w, "DB1.DBD4:REAL", "DB1.DBX0.3", "DB1.DBX0.2", "DB1.DBB0", "T3", "C0", "M0.0", "IB15",
                    "QB15")).extracting(d -> d.data().hex())
                    .containsExactly("41480000", "01", "00", "08", "0025", "0000", "00", "00", "00");
            assertThat(read(w, "DB2.DBB0", "DB1.DBB999", "DB1.DBW999", "IB16", "PB0", "T10", "DB1.DBB1"))
                    .extracting(d -> d.code().code()).containsExactly(0x0A, 0xFF, 5, 5, 5, 5, 0xFF);
            // The raw forms that the addresses do not give.
            Item good = item("DB1.DBB0");
            for (var c : java.util.Map.of(new Item(1, 2, 1, 0x84, 0), 5, new Item(2, 1, 1, 0x84, 3), 5,
                    new Item(99, 1, 1, 0x84, 0), 6, new Item(2, 1, 0, 0x1D, 0), 7, new Item(2, 0, 1, 0x84, 0), 5,
                    new Item(4, 1, 1, 0x85, 0), 0xFF, new Item(2, 65_535, 1, 0x84, 0), 5).entrySet()) {
                Pdu answer = w.ask(Variables.read(List.of(c.getKey(), good)));
                assertThat(answer.data().unsigned(0, 1)).as(c.getKey().toString()).isEqualTo((long) c.getValue());
            }
            // The transport size of the answer follows the element size: CHAR, WORD, INT, DWORD, DINT, REAL, two of each.
            Pdu sizes = w.ask(Variables.read(IntStream.of(3, 4, 5, 6, 7, 8).mapToObj(e -> new Item(e, 2, 1, 0x84, 0)).toList()));
            assertThat(sizes.data().hex()).isEqualTo("ff0900020800" + "ff04002008000000" + "ff05002008000000"
                    + "ff0400400800000041480000" + "ff0400400800000041480000" + "ff0700080800000041480000");
            // The short form: each range has its own code. It cannot write.
            Pdu ranges = w.ask(Pdu.job(S7Data.ofHex("04011211b00304000100040100090000020001ffff"), S7Data.empty()));
            assertThat(ranges.data().hex()).isEqualTo("ff090007ff414800000a05");
            assertThat(w.ask(Pdu.job(S7Data.ofHex("05011207b0010100010000"), S7Data.ofHex("0004000801"))).data().hex())
                    .isEqualTo("05");
            Pdu other = w.ask(Pdu.job(S7Data.ofHex("04011207b2010400010010"), S7Data.empty()));
            assertThat(other.data().hex()).isEqualTo("05000000");
            // 462 octets fit in 480, 463 do not.
            assertThat(read(w, "DB1.DBB0:BYTE[462]").get(0).code().success()).isTrue();
            assertThat(w.ask(Variables.read(List.of(item("DB1.DBB0:BYTE[463]")))).error()).isEqualTo(0x8500);
            Pdu many = Variables.read(IntStream.range(0, 20).mapToObj(i -> item("DB300.DBB0:BYTE[60000]")).toList());
            assertThat(w.ask(many).error()).isEqualTo(0x8500);
            assertThat(w.ask(Pdu.job(S7Data.ofHex("0402120a"), S7Data.empty())).error()).isEqualTo(0x8500);
            assertThat(w.ask(Pdu.job(S7Data.ofHex("0400"), S7Data.empty())).error()).isEqualTo(0x8500);
            read(w, "DB1.DBB0");
        }
    }

    @Test
    @Requirement({"REQ-CTL-004", "REQ-RC-003", "SEC-DANGER-001"})
    void everyChangeIsRefusedByDefault() throws Exception {
        try (Wire w = open(builder())) {
            for (String a : List.of("DB1.DBB0", "M0.0", "QB0")) {
                assertThat(write(w, a, "01")).containsExactly(ReturnCode.ACCESS_DENIED);
            }
            assertThat(write(w, "T0", "0001")).containsExactly(ReturnCode.ACCESS_DENIED);
            assertThat(w.ask(Control.stop()).error()).isEqualTo(0x8703);
            assertThat(w.ask(Control.start(true)).error()).isEqualTo(0x8703);
            assertThat(server.state()).isEqualTo(CpuState.RUN);
            assertThat(w.ask(UserData.request(UserData.CLOCK, 2, Bcd.clock(LocalDateTime.now()))).error())
                    .isEqualTo(0xD241);
            for (String setting : List.of("allowDataBlock", "allowArea", "allowControl", "allowClock")) {
                awaitEvent(setting);
            }
            assertThat(memory.get("DB1.DBB0").asLong()).isZero();
            assertThat(memory.get("T0").asDuration()).isZero();
        }
    }

    @Test
    @Requirement({"REQ-WRITE-002", "REQ-WRITE-003", "REQ-WRITE-004", "REQ-WRITE-005"})
    void allowedWrites() throws Exception {
        LinkedBlockingQueue<WriteEvent> written = new LinkedBlockingQueue<>();
        AccessPolicy policy = AccessPolicy.builder().allowDataBlock(1).allowArea(S7Area.COUNTERS).build();
        memory.set("DB1.DBB0", S7Value.of(S7Type.BYTE, 0xF0));
        try (Wire w = open(builder().policy(policy).onWrite(written::add))) {
            assertThat(write(w, "DB1.DBX0.0", "01")).containsExactly(ReturnCode.SUCCESS);
            assertThat(write(w, "DB1.DBX0.7", "00")).containsExactly(ReturnCode.SUCCESS);
            assertThat(memory.get("DB1.DBB0").asLong()).isEqualTo(0x71);
            WriteEvent bit = written.poll(5, TimeUnit.SECONDS);
            assertThat(bit.address()).hasToString("DB1.DBX0.0");
            assertThat(bit.touches(S7Address.parse("DB1.DBW0"))).isTrue();
            assertThat(bit.touches(S7Address.parse("DB1.DBX0.1"))).isFalse();
            assertThat(bit.touches(S7Address.parse("DB300.DBB0"))).isFalse();
            assertThat(bit.touches(S7Address.parse("MB0"))).isFalse();
            written.poll(5, TimeUnit.SECONDS);
            List<Item> items = List.of(item("DB9.DBB0"), item("DB1.DBW10"), item("DB300.DBB0"), item("C2"),
                    item("DB1.DBB999:BYTE[1]"), item("DB1.DBW998"));
            Pdu answer = w.ask(Variables.write(items, List.of(S7Data.ofHex("01"), S7Data.ofHex("0102"),
                    S7Data.ofHex("01"), S7Data.ofHex("0123"), S7Data.ofHex("01"), S7Data.ofHex("010203"))));
            assertThat(Variables.writeResult(answer, 6)).extracting(ReturnCode::code)
                    .containsExactly(0x0A, 0xFF, 3, 0xFF, 0xFF, 7);
            assertThat(memory.get("DB1.DBW10").asLong()).isEqualTo(0x0102);
            assertThat(memory.get("C2").asLong()).isEqualTo(123);
            assertThat(memory.get("DB1.DBW998").asLong()).isEqualTo(1); // Only the octet at 999.
            assertThat(written.poll(5, TimeUnit.SECONDS).data().hex()).isEqualTo("0102");
            assertThat(written.poll(5, TimeUnit.SECONDS).touches(S7Address.parse("C0:COUNTER[3]"))).isTrue();
            assertThat(w.ask(Pdu.job(S7Data.ofHex("0501120a10020001000184000000"), S7Data.empty())).error())
                    .isEqualTo(0x8500);
        }
    }

    @Test
    @Requirement("SEC-RES-001")
    void aSlowListenerLosesNotificationsAndKeepsTheMemory() throws Exception {
        List<Runnable> waiting = new CopyOnWriteArrayList<>();
        try (Wire w = open(S7Server.builder(LOOPBACK).memory(memory).callbackExecutor(waiting::add)
                .policy(AccessPolicy.builder().allowDataBlock(1).build()).onWrite(e -> {
                }))) {
            for (int i = 0; i < 300; i++) {
                assertThat(write(w, "DB1.DBB" + i, "07")).containsExactly(ReturnCode.SUCCESS);
            }
            assertThat(waiting).hasSizeLessThan(2 * 256 + 1);
            assertThat(server.statistics().count(DiagnosticEvent.Type.SECURITY_OVERLOAD)).isEqualTo(300 - 256);
            assertThat(memory.get("DB1.DBB299").asLong()).isEqualTo(7);
            waiting.forEach(Runnable::run);
            write(w, "DB1.DBB0", "08");
            assertThat(server.statistics().count(DiagnosticEvent.Type.SECURITY_OVERLOAD)).isEqualTo(300 - 256);
        }
    }

    @Test
    void theApplicationDecidesWrites() throws Exception {
        CompletableFuture<ReturnCode> later = new CompletableFuture<>();
        WriteHandler handler = e -> switch (e.address().start()) {
            case 0 -> CompletableFuture.completedFuture(ReturnCode.SUCCESS);
            case 1 -> CompletableFuture.completedFuture(ReturnCode.HARDWARE_FAULT);
            case 2 -> throw new IllegalStateException("isolated");
            case 3 -> CompletableFuture.failedFuture(new IllegalStateException("isolated"));
            case 4 -> CompletableFuture.completedFuture(null);
            case 5 -> later;
            default -> new CompletableFuture<>();
        };
        ServerLimits d = ServerLimits.defaults();
        try (Wire w = open(builder().policy(AccessPolicy.builder().allowDataBlock(1).build())
                .writeHandler(handler, Duration.ofMillis(300)).limits(new ServerLimits(4, 4, 2, 240, 4,
                        d.handshakeTimeout(), d.idleTimeout(), d.partialTimeout())))) {
            List<Item> items = IntStream.range(0, 5).mapToObj(i -> item("DB1.DBB" + i)).toList();
            Pdu job = Variables.write(items, items.stream().map(i -> S7Data.ofHex("07")).toList());
            assertThat(Variables.writeResult(w.ask(job), 5)).extracting(ReturnCode::code)
                    .containsExactly(0xFF, 1, 1, 1, 1);
            assertThat(memory.get("DB1.DBB0:BYTE[5]").asData().hex()).isEqualTo("0700000000");
            Pdu slow = Variables.write(List.of(item("DB1.DBB5")), List.of(S7Data.ofHex("07"))).withReference(1);
            Pdu never = Variables.write(List.of(item("DB1.DBB6")), List.of(S7Data.ofHex("07"))).withReference(2);
            w.send(slow);
            w.send(never);
            assertThat(w.ask(slow.withReference(3)).error()).isEqualTo(0x8302); // Two jobs wait already.
            assertThat(w.ask(Variables.read(List.of(item("DB1.DBB0"))).withReference(4)).reference()).isEqualTo(4);
            later.complete(ReturnCode.SUCCESS);
            Pdu first = w.answer();
            assertThat(first.reference()).isEqualTo(1);
            assertThat(first.data().hex()).isEqualTo("ff");
            Pdu second = w.answer();
            assertThat(second.reference()).isEqualTo(2);
            assertThat(second.data().hex()).isEqualTo("01");
            awaitEvent("writeHandler");
            // The client leaves while the application decides.
            w.send(never);
        }
        Thread.sleep(400);
        assertThat(server.statistics().count(DiagnosticEvent.Type.HANDLER_ERROR)).isGreaterThanOrEqualTo(4);
        assertThatIllegalArgumentException().isThrownBy(() -> builder().writeHandler(handler, Duration.ZERO));
    }

    @Test
    @Requirement({"REQ-SZL-008", "REQ-SZL-009", "REQ-UD-007", "REQ-UD-001", "REQ-UD-002", "REQ-UD-005", "REQ-CLK-001", "REQ-ERR-001", "REQ-ERR-003"})
    void identityStateClockAndBlocks() throws Exception {
        CpuIdentity id = new CpuIdentity("6ES7 000-0AA00-0AA0", "1.2.3", "station", "cpu", "type", "S 1", "text");
        LocalDateTime now = LocalDateTime.of(2026, 12, 23, 1, 2, 3);
        SystemStatusList own = new SystemStatusList(0x00A0, 0, IntStream.range(0, 100)
                .mapToObj(i -> S7Data.of(new byte[20])).toList());
        LinkedBlockingQueue<CpuState> states = new LinkedBlockingQueue<>();
        try (Wire w = open(builder().identity(id).statusList(own).onStateChange(states::add)
                .clock(Clock.fixed(Instant.from(now.toInstant(ZoneOffset.UTC)), ZoneOffset.UTC))
                .policy(AccessPolicy.builder().allowClock().allowControl().build()))) {
            assertThat(StatusLists.identity(list(w, 0x11, 0), list(w, 0x1C, 0))).isEqualTo(id);
            // The order of a CPU, without a gap: common clients read the texts at a fixed position.
            assertThat(list(w, 0x11, 0).records()).extracting(r -> r.unsigned(0, 2)).containsExactly(1L, 6L, 7L);
            assertThat(list(w, 0x1C, 0).records()).extracting(r -> r.unsigned(0, 2))
                    .containsExactly(1L, 2L, 3L, 4L, 5L, 7L);
            assertThat(list(w, 0x131, 1).records().get(0).unsigned(2, 2)).isEqualTo(480);
            assertThat(StatusLists.protection(list(w, 0x232, 4)).selectorLevel()).isEqualTo(1);
            assertThat(StatusLists.protection(list(w, 0x132, 4)).selectorLevel()).isEqualTo(1);
            assertThat(list(w, 0xA0, 0)).isEqualTo(own); // 2008 octets, in several parts.
            assertThat(list(w, 0, 0).records()).extracting(S7Data::hex)
                    .containsExactly("0000", "0011", "001c", "00a0", "0131", "0132", "0232", "0424");
            assertThat(szl(w, 0x999, 0).error()).isEqualTo(0xD401);
            assertThat(szl(w, 0x11, 9).error()).isEqualTo(0xD402);
            assertThat(w.ask(UserData.request(UserData.CPU, 1, S7Data.ofHex("0011"))).error()).isEqualTo(0x8500);

            assertThat(StatusLists.state(list(w, 0x424, 0))).isEqualTo(CpuState.RUN);
            assertThat(w.ask(Control.stop()).error()).isZero();
            assertThat(states.poll(5, TimeUnit.SECONDS)).isEqualTo(CpuState.STOP);
            assertThat(StatusLists.state(list(w, 0x424, 0))).isEqualTo(CpuState.STOP);
            assertThat(w.ask(Control.start(false)).error()).isZero();
            assertThat(server.state()).isEqualTo(CpuState.RUN);
            server.state(CpuState.HOLD);
            assertThat(StatusLists.state(list(w, 0x424, 0))).isEqualTo(CpuState.HOLD);
            assertThat(w.ask(Pdu.job(S7Data.ofHex("28000000000000fd0000055f494e5345"), S7Data.empty())).error())
                    .isEqualTo(0x8104);

            assertThat(Bcd.clock(w.ask(UserData.request(UserData.CLOCK, 1, S7Data.empty())).data())).isEqualTo(now);
            assertThat(w.ask(UserData.request(UserData.CLOCK, 2, Bcd.clock(now.plusDays(1)))).error()).isZero();
            assertThat(Bcd.clock(w.ask(UserData.request(UserData.CLOCK, 1, S7Data.empty())).data()))
                    .isEqualTo(now.plusDays(1));
            assertThat(w.ask(UserData.request(UserData.CLOCK, 2, S7Data.ofHex("001999999999999999ff"))).error())
                    .isEqualTo(0xDC01);

            assertThat(Blocks.counts(w.ask(UserData.request(UserData.BLOCKS, 1, S7Data.empty())).data()))
                    .containsEntry(BlockType.DB, 2).containsEntry(BlockType.FC, 0);
            assertThat(Blocks.list(BlockType.DB, w.ask(UserData.request(UserData.BLOCKS, 2,
                    Blocks.listRequest(BlockType.DB))).data())).extracting(BlockEntry::number).containsExactly(1, 300);
            assertThat(w.ask(UserData.request(UserData.BLOCKS, 2, Blocks.listRequest(BlockType.FC))).error())
                    .isEqualTo(0xD209);
            assertThat(Blocks.info(BlockType.DB, w.ask(UserData.request(UserData.BLOCKS, 3,
                    Blocks.infoRequest(BlockType.DB, 1))).data()).workMemory()).isEqualTo(1_000);
            for (BlockType t : List.of(BlockType.DB, BlockType.FC)) {
                assertThat(w.ask(UserData.request(UserData.BLOCKS, 3, Blocks.infoRequest(t, 9))).error()).isEqualTo(0xD209);
            }
            assertThat(w.ask(UserData.request(UserData.SECURITY, 1, Control.password("x".toCharArray()))).error())
                    .isEqualTo(0x8104);
            assertThat(w.ask(Blocks.startUpload(BlockType.DB, 1)).error()).isEqualTo(0x8104);
            Pdu unknown = w.ask(Pdu.job(S7Data.ofHex("77"), S7Data.empty()).withReference(5));
            assertThat(unknown.error()).isEqualTo(0x8104);
            assertThat(unknown.reference()).isEqualTo(5);
            // A request with the type of an indication, as one common client sends it.
            UserData typeless = UserData.decode(w.ask(new Pdu(Pdu.USER_DATA, 9, 0, S7Data.ofHex("0001120411040101"),
                    S7Data.ofHex("ff09000404240000"))));
            assertThat(typeless.kind()).isEqualTo(UserData.ANSWER);
            assertThat(typeless.data().hex()).startsWith("0424000000140001");
            // What is not a request gets no answer.
            w.send(new Pdu(Pdu.USER_DATA, 1, 0, S7Data.ofHex("0100101000000300"), S7Data.empty()));
            w.send(UserData.request(4, 1, S7Data.empty()).refuse(1).pdu(1));
            w.send(new Pdu(Pdu.ACK_DATA, 1, 0, S7Data.empty(), S7Data.empty()));
            read(w, "DB1.DBB0");
        }
    }

    private static UserData szl(Wire w, int id, int index) throws IOException {
        return w.ask(UserData.request(UserData.CPU, 1, StatusLists.request(id, index)));
    }

    private static SystemStatusList list(Wire w, int id, int index) throws IOException {
        Writer all = new Writer();
        UserData u = szl(w, id, index);
        all.octets(u.data());
        while (u.more()) {
            u = UserData.decode(w.ask(u.next(7)));
            assertThat(u.error()).isZero();
            all.octets(u.data());
        }
        return StatusLists.decode(all.data());
    }

    @Test
    @Requirement("SEC-RES-001")
    void openAnswersAreBounded() throws Exception {
        SystemStatusList own = new SystemStatusList(0x00A0, 0, IntStream.range(0, 100)
                .mapToObj(i -> S7Data.of(new byte[20])).toList());
        try (Wire w = open(builder().statusList(own))) {
            UserData first = szl(w, 0xA0, 0);
            for (int i = 0; i < 300; i++) {
                szl(w, 0xA0, 0);
            }
            assertThat(w.ask(new UserData(4, 4, 1, 200, 0, false, 0, ReturnCode.NOT_FOUND, S7Data.empty())).error())
                    .isEqualTo(0x8401);
            assertThat(first.more()).isTrue();
            UserData last = szl(w, 0xA0, 0);
            assertThat(w.ask(new UserData(4, 7, 1, last.sequence(), 0, false, 0, ReturnCode.NOT_FOUND, S7Data.empty()))
                    .error()).isEqualTo(0x8401);
        }
    }

    @Test
    @Requirement({"REQ-ROB-002", "REQ-ROB-003", "REQ-COTP-007", "SEC-RES-001", "SEC-RES-002", "SEC-RES-003", "SEC-PKT-001"})
    void aFaultyClientLosesItsOwnConnectionOnly() throws Exception {
        try (Wire good = open(builder().limits(new ServerLimits(20, 20, 4, 480, 4, Duration.ofMillis(300),
                Duration.ofMillis(1_500), Duration.ofMillis(300))))) {
            byte[][] bad = {{4, 0, 0, 7, 2, (byte) 0xF0, 0}, {3, 0, 0, 5, 0}, {3, 0, (byte) 0xFF, (byte) 0xFF},
                S7Data.ofHex("0300000702f080").bytes(), S7Data.ofHex("0300000b06d00000000100").bytes(),
                S7Data.ofHex("0300000b06800000000100").bytes(), {3, 0}, {}};
            for (byte[] b : bad) {
                try (Wire w = new Wire(server.address())) {
                    w.raw(b);
                    assertThat(w.closed()).as(S7Data.of(b).hex()).isTrue();
                }
                read(good, "DB1.DBB0");
            }
            for (String afterConnect : List.of("02f08033", "02f08032010000000000010000", "02f08032010000000000020000" + "0400",
                    "0de00000000100c1020100c2020102", "02f08032010000000000080000f00000010001007f")) {
                try (Wire w = new Wire(server.address())) {
                    w.connect(10);
                    w.tpdu(S7Data.ofHex(afterConnect));
                    assertThat(w.closed()).as(afterConnect).isTrue();
                }
                read(good, "DB1.DBB0");
            }
            try (Wire w = Wire.open(server.address())) { // A message that never ends.
                S7Data part = new Cotp.Data(false, S7Data.of(new byte[400])).encode();
                w.tpdu(part);
                w.tpdu(part);
                assertThat(w.closed()).isTrue();
            }
            try (Wire w = Wire.open(server.address())) { // Silence.
                for (int i = 0; i < 20; i++) {
                    Thread.sleep(100);
                    read(good, "DB1.DBB0");
                }
                assertThat(w.closed()).isTrue();
            }
        }
        awaitEvent("handshakeTimeout");
    }

    @Test
    @Requirement({"REQ-ROB-001", "REQ-ROB-003", "SEC-INPUT-001", "SEC-INPUT-002"})
    void hostileInputNeverStopsTheServer() throws Exception {
        try (Wire good = open(builder().policy(AccessPolicy.builder().allowDataBlock(1).allowClock().build()))) {
            Random random = new Random(42);
            List<Object> frames = new java.util.ArrayList<>(Kb.array(Kb.object("regression/fuzz-cases.json"), "cases"));
            frames.addAll(Kb.array(Kb.object("regression/frame-vectors.json"), "vectors"));
            for (Object o : frames) {
                byte[] frame = S7Data.ofHex((String) MiniJson.object(o).get("hex")).bytes();
                for (int round = 0; round < 3 && frame.length > 0; round++) {
                    byte[] b = frame.clone();
                    for (int i = 0; i < round; i++) {
                        b[random.nextInt(b.length)] = (byte) random.nextInt();
                    }
                    try (Wire w = Wire.open(server.address())) {
                        w.raw(b);
                    } catch (IOException e) {
                        assertThat(e.getMessage()).isNotNull(); // The server closed first.
                    }
                }
            }
            read(good, "DB1.DBB0");
            assertThat(server.statistics().count(DiagnosticEvent.Type.HANDLER_ERROR)).isZero();
        }
    }

    @Test
    @Requirement({"REQ-ROB-002", "SEC-RES-001", "SEC-NET-001"})
    void connectionsAreBoundedAndFiltered() throws Exception {
        ServerLimits d = ServerLimits.defaults();
        try (Wire one = open(builder().limits(new ServerLimits(3, 2, 1, 240, 4, d.handshakeTimeout(), d.idleTimeout(),
                d.partialTimeout()))); Wire two = Wire.open(server.address()); Wire three = new Wire(server.address())) {
            assertThat(three.closed()).isTrue();
            awaitEvent("connectionsPerPeer");
            read(one, "DB1.DBB0");
            read(two, "DB1.DBB0");
        }
        server.close();
        try (Wire one = open(builder().limits(new ServerLimits(1, 2, 1, 240, 4, d.handshakeTimeout(), d.idleTimeout(),
                d.partialTimeout()))); Wire two = new Wire(server.address())) {
            assertThat(two.closed()).isTrue();
            read(one, "DB1.DBB0");
        }
        server.close();
        server = builder().allowPeers(new IpNetwork(InetAddress.getByName("192.0.2.0"), 24)).build();
        server.start();
        try (Wire w = new Wire(server.address())) {
            assertThat(w.closed()).isTrue();
        }
        awaitEvent("allowPeers");
        S7Server second = S7Server.builder(server.address()).build();
        assertThatThrownBy(second::start).isInstanceOf(BindException.class);
        second.close();
        assertThatThrownBy(second::start).isInstanceOf(IllegalStateException.class);
    }

    @Test
    @Requirement("SEC-LIFE-001")
    void closeEndsEverything() throws Exception {
        for (int i = 0; i < 20; i++) {
            try (S7Server s = builder().build()) {
                s.start();
                try (Wire w = Wire.open(s.address())) {
                    s.close();
                    assertThat(w.closed()).isTrue();
                }
            }
        }
        Thread.sleep(50);
        assertThat(Thread.getAllStackTraces().keySet()).noneMatch(t -> t.getName().startsWith("s7comm-server"));
        var mine = java.util.concurrent.Executors.newSingleThreadExecutor();
        builder().callbackExecutor(mine).build().close();
        assertThat(mine.isShutdown()).isFalse();
        mine.shutdown();
    }

    @Test
    void theBuildersCheckTheirValues() {
        ServerLimits d = ServerLimits.defaults();
        Duration s = Duration.ofSeconds(1);
        S7Memory.Builder m = S7Memory.builder();
        CpuIdentity longName = new CpuIdentity("", "1.0.0", "x".repeat(33), "", "", "", "");
        for (Runnable r : List.<Runnable>of(() -> new ServerLimits(0, 1, 1, 240, 4, s, s, s),
                () -> new ServerLimits(1, 0, 1, 240, 4, s, s, s), () -> new ServerLimits(1, 1, 33, 240, 4, s, s, s),
                () -> new ServerLimits(1, 1, 1, 239, 4, s, s, s), () -> new ServerLimits(1, 1, 1, 8_193, 4, s, s, s),
                () -> new ServerLimits(1, 1, 1, 240, 4, Duration.ZERO, s, s), () -> m.dataBlock(0, 1),
                () -> m.dataBlock(1, 0), () -> m.dataBlock(1, 65_537), () -> m.area(S7Area.TIMERS, 1),
                () -> m.area(S7Area.DATA_BLOCK, 1), () -> m.timers(0), () -> AccessPolicy.builder().allowDataBlock(0),
                () -> builder().identity(longName),
                () -> builder().identity(new CpuIdentity("", "1.0", "", "", "", "", "")),
                () -> builder().identity(new CpuIdentity("", "1.0.256", "", "", "", "", "")),
                () -> builder().statusList(new SystemStatusList(1, 0, List.of(S7Data.ofHex("01"), S7Data.empty()))),
                () -> memory.get("DB2.DBB0"), () -> memory.set("DB1.DBB1000", S7Value.of(S7Type.BYTE, 1)),
                () -> memory.set("DB1.DBW0:INT", S7Value.dint(1)))) {
            assertThatIllegalArgumentException().isThrownBy(r::run);
        }
        assertThat(d.pduLength()).isEqualTo(480);
        m.build();
        assertThatThrownBy(() -> m.dataBlock(1, 1)).isInstanceOf(IllegalStateException.class);
        assertThat(memory.get("DB1.DBX0.0").asBoolean()).isFalse();
    }

    @Test
    void ipNetworks() throws Exception {
        IpNetwork n = new IpNetwork(InetAddress.getByName("192.0.2.0"), 25);
        assertThat(n.contains(InetAddress.getByName("192.0.2.127"))).isTrue();
        assertThat(n.contains(InetAddress.getByName("192.0.2.128"))).isFalse();
        assertThat(n.contains(InetAddress.getByName("::1"))).isFalse();
        assertThat(n).isEqualTo(new IpNetwork(InetAddress.getByName("192.0.2.0"), 25))
                .hasSameHashCodeAs(new IpNetwork(InetAddress.getByName("192.0.2.0"), 25)).isNotEqualTo("x");
        assertThatIllegalArgumentException().isThrownBy(() -> new IpNetwork(InetAddress.getByName("192.0.2.0"), 33));
    }

    private static UserData cyclic(int subfunction, int sequence, String data) {
        return new UserData(UserData.REQUEST, 2, subfunction, sequence, 0, false, 0, ReturnCode.SUCCESS, S7Data.ofHex(data));
    }

    /** Sends the short parameters, with a sequence number, as the recorded requests have them. */
    private static UserData subscribe(Wire w, int subfunction, int sequence, String data) throws IOException {
        Pdu p = cyclic(subfunction, 0, data).pdu(7);
        byte[] params = p.parameters().bytes();
        params[7] = (byte) sequence;
        return UserData.decode(w.ask(new Pdu(Pdu.USER_DATA, 7, 0, S7Data.of(params), p.data())));
    }

    @Test
    @Requirement({"REQ-CYC-001", "REQ-CYC-002", "REQ-CYC-003", "REQ-CYC-004", "REQ-CYC-005"})
    void subscriptions() throws Exception {
        try (Wire w = open(builder())) {
            // 100 ms: DB1 octets 0 and 1, DB1 octets 4 to 7, DB9 does not exist.
            UserData first = subscribe(w, 5, 0, "000100011211b003020001000004000100040100090000");
            assertThat(first.sequence()).isEqualTo(1);
            assertThat(first.data().hex()).isEqualTo("0001ff090009ff0000ff000000000a");
            memory.set("DB1.DBD4:REAL", S7Value.real(12.5f));
            Pdu change = w.answer();
            assertThat(change.reference()).isZero();
            assertThat(change.parameters().hex()).isEqualTo("000112081202050100000000");
            assertThat(UserData.decode(change).data().hex()).isEqualTo("0001ff090007feff41480000fe");
            // Other addresses for the same subscription; the usual form always gives the value.
            UserData other = subscribe(w, 7, 1, "00020001120a100200010001840000001207b0010100010002");
            assertThat(other.data().hex()).isEqualTo("0002ff0400080000ff090002ff00");
            memory.set("DB1.DBB2", S7Value.of(S7Type.BYTE, 9L));
            UserData second = UserData.decode(w.answer());
            assertThat(second.subfunction()).isEqualTo(7);
            assertThat(second.data().hex()).isEqualTo("0002ff0400080000ff090002ff09");
            assertThat(subscribe(w, 7, 9, "000100011207b0010100010002").error()).isEqualTo(0x8401);
            assertThat(subscribe(w, 4, 0, "0509").error()).isEqualTo(0x8401);
            assertThat(subscribe(w, 1, 0, "000100011207b0010100010002").error()).isEqualTo(0x8104);
            assertThat(subscribe(w, 5, 0, "000100001207b0010100010002").error()).isEqualTo(0x8500);
            assertThat(subscribe(w, 5, 0, "00010001120a1002ffff000184000000").error()).isEqualTo(0x8500);
            assertThat(w.ask(cyclic(4, 0, "0501").pdu(8)).data().hex()).isEqualTo("0a000000");
            memory.set("DB1.DBB2", S7Value.of(S7Type.BYTE, 10L));
            Thread.sleep(250);
            read(w, "DB1.DBB2"); // The next message is this answer.
        }
        assertThat(events).anyMatch(e -> e.type() == DiagnosticEvent.Type.SECURITY_MALFORMED);
    }

    @Test
    @Requirement({"REQ-CYC-001", "SEC-RES-001"})
    void subscriptionsHaveABound() throws Exception {
        ServerLimits d = ServerLimits.defaults();
        String request = "000100011207b0010100010002";
        try (Wire w = open(builder().limits(new ServerLimits(4, 4, 1, 240, 1, d.handshakeTimeout(), Duration.ofMillis(300),
                d.partialTimeout())))) {
            assertThat(subscribe(w, 5, 0, request).error()).isZero();
            assertThat(subscribe(w, 5, 0, request).error()).isEqualTo(0x8302);
            awaitEvent("ServerLimits subscriptions");
            Thread.sleep(600); // A silent client with a subscription stays.
            memory.set("DB1.DBB2", S7Value.of(S7Type.BYTE, 1L));
            assertThat(UserData.decode(w.answer()).data().hex()).isEqualTo("0001ff090002ff01");
        }
        server.close();
        try (Wire w = open(builder().limits(new ServerLimits(4, 4, 1, 240, 0, d.handshakeTimeout(), d.idleTimeout(),
                d.partialTimeout())))) {
            assertThat(subscribe(w, 5, 0, request).error()).isEqualTo(0x8104);
        }
    }

    @Test
    void anomalyReportsNameTheReportInTheEvent() throws Exception {
        try (Wire w = open(builder().anomalyReports(true))) {
            assertThat(w.ask(Pdu.job(S7Data.ofHex("0501120a10020001000184000000"), S7Data.ofHex("00040010abcdef"))).error())
                    .isEqualTo(0x8500);
            awaitEvent("(report ");
        }
    }
}
