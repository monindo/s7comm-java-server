package com.monindo.protocol.s7comm.server.snippets;

import static org.assertj.core.api.Assertions.assertThat;

import com.monindo.protocol.s7comm.ReturnCode;
import com.monindo.protocol.s7comm.S7Address;
import com.monindo.protocol.s7comm.S7Area;
import com.monindo.protocol.s7comm.S7Type;
import com.monindo.protocol.s7comm.S7Value;
import com.monindo.protocol.s7comm.server.AccessPolicy;
import com.monindo.protocol.s7comm.server.RequestDecision;
import com.monindo.protocol.s7comm.server.RequestEvent;
import com.monindo.protocol.s7comm.server.RequestHandler;
import com.monindo.protocol.s7comm.server.S7Memory;
import com.monindo.protocol.s7comm.server.S7Server;
import com.monindo.protocol.s7comm.server.ServerLimits;
import com.monindo.protocol.s7comm.server.WriteHandler;
import com.monindo.protocol.s7comm.server.plus.SymbolWriteHandler;
import java.net.InetAddress;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.Test;

/** The code examples of the Javadoc. */
class JavadocSnippetsTest {

    /** The examples name a documentation address; the tests bind a free port of the loopback. */
    private record InetSocketAddress(String host, int port) {
        java.net.InetSocketAddress real() {
            return new java.net.InetSocketAddress(InetAddress.getLoopbackAddress(), 0);
        }
    }

    private static final class Fake {
        static S7Server.Builder builder(InetSocketAddress a) {
            return S7Server.builder(a.real());
        }
    }

    private static void work() {
        // The application.
    }

    @Test
    void quickStart() throws Exception {
        // @start region=quick-start
        S7Memory memory = S7Memory.builder().dataBlock(1, 256).build();
        // @replace substring="Fake" replacement="S7Server" :
        try (S7Server server = Fake.builder(new InetSocketAddress("192.0.2.10", 102)).memory(memory).build()) {
            server.start();
            memory.set("DB1.DBD4:REAL", S7Value.real(12.5f));
            work();
        }
        // @end
        assertThat(memory.get("DB1.DBD4:REAL").asDouble()).isEqualTo(12.5);
    }

    @Test
    void requests() {
        // @start region=request-handler
        RequestHandler handler = event -> CompletableFuture.completedFuture(switch (event.kind()) {
            case READ -> RequestDecision.codes(event.addresses().stream()
                    .map(a -> a.dataBlock() == 9 ? ReturnCode.NOT_FOUND : ReturnCode.SUCCESS).toList());
            case WRITE -> RequestDecision.error(0x8104); // As a CPU without PUT/GET.
            default -> RequestDecision.proceed();
        });
        // @end
        assertThat(handler.request(new RequestEvent(null, RequestEvent.Kind.OTHER, java.util.List.of())))
                .isCompletedWithValue(RequestDecision.proceed());
    }

    @Test
    void memory() {
        // @start region=memory
        S7Memory memory = S7Memory.builder()
                .dataBlock(1, 256)
                .dataBlock(2, 1_024)
                .area(S7Area.MARKERS, 128)
                .counters(16)
                .build();
        memory.set("DB1.DBW0:INT", S7Value.int16(1_500));
        long speed = memory.get("DB1.DBW0:INT").asLong();
        // @end
        assertThat(speed).isEqualTo(1_500);
    }

    @Test
    void settings() {
        // @start region=policy
        AccessPolicy policy = AccessPolicy.builder()
                .allowDataBlock(2)
                .allowArea(S7Area.MARKERS)
                .build();
        // @end
        assertThat(policy.allowsWrite(S7Area.DATA_BLOCK, 1)).isFalse();
        assertThat(policy.allowsWrite(S7Area.DATA_BLOCK, 2)).isTrue();
        // @start region=limits
        ServerLimits d = ServerLimits.defaults();
        ServerLimits large = new ServerLimits(100, d.connectionsPerPeer(), d.parallelJobs(), 960, d.subscriptions(),
                d.handshakeTimeout(), d.idleTimeout(), d.partialTimeout());
        // @end
        assertThat(large.connections()).isEqualTo(100);
        S7Address setpoint = S7Address.db(2, 0, S7Type.REAL);
        // @start region=write-handler
        WriteHandler handler = event -> {
            if (!event.touches(setpoint)) {
                return CompletableFuture.completedFuture(ReturnCode.ACCESS_DENIED);
            }
            return sendToDevice(event.data().bytes()).thenApply(done -> ReturnCode.SUCCESS);
        };
        // @end
        // @start region=symbol-write-handler
        SymbolWriteHandler names = event -> {
            if (!event.name().equals("Tank.setpoint")) {
                return CompletableFuture.completedFuture(false);
            }
            return sendToDevice(event.value().asDouble()).thenApply(done -> true);
        };
        // @end
        assertThat(names).isNotNull();
        S7Server.builder(new java.net.InetSocketAddress(0)).writeHandler(handler, Duration.ofSeconds(1)).build().close();
    }

    private static CompletableFuture<Void> sendToDevice(double value) {
        return CompletableFuture.completedFuture(null);
    }

    private static CompletableFuture<Void> sendToDevice(byte[] octets) {
        return CompletableFuture.completedFuture(null);
    }
}
