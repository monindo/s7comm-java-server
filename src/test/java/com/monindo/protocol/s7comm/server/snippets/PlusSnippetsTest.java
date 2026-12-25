package com.monindo.protocol.s7comm.server.snippets;

import static org.assertj.core.api.Assertions.assertThat;

import com.monindo.protocol.s7comm.S7Area;
import com.monindo.protocol.s7comm.S7Type;
import com.monindo.protocol.s7comm.S7Value;
import com.monindo.protocol.s7comm.server.AccessPolicy;
import com.monindo.protocol.s7comm.server.plus.S7PlusServer;
import com.monindo.protocol.s7comm.server.plus.SymbolMemory;
import com.monindo.protocol.s7comm.wire.PlusWire;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import org.junit.jupiter.api.Test;

/** The code examples of the Javadoc of S7comm-plus. */
class PlusSnippetsTest {

    @Test
    void memory() {
        // @start region=memory
        SymbolMemory memory = SymbolMemory.builder()
                .dataBlock(1, "Tank", tank -> tank
                        .variable("level", S7Type.REAL)
                        .text("product", S7Type.STRING, 20)
                        .structures("pump", pump -> pump.variable("speed", S7Type.INT), 1, 4))
                .tags(S7Area.MARKERS, tags -> tags.variable("Start", S7Type.BOOL))
                .build();
        memory.set("Tank.level", S7Value.real(12.5f));
        memory.set("Tank.pump[2].speed", S7Value.int16(1_480));
        // @end
        assertThat(memory.get("Tank.pump[2].speed").asLong()).isEqualTo(1_480);
    }

    @Test
    void server() throws IOException {
        SymbolMemory memory = SymbolMemory.builder().dataBlock(1, "Tank", t -> t.variable("level", S7Type.REAL)).build();
        InetSocketAddress bind = new InetSocketAddress(InetAddress.getLoopbackAddress(), 0);
        // @start region=server
        try (S7PlusServer server = S7PlusServer.builder(bind)
                .memory(memory)
                .policy(AccessPolicy.builder().allowDataBlock(1).build())
                .onWrite(write -> System.out.println(write.name() + " = " + write.value()))
                .build()) {
            server.start();
            System.out.println("the clients need " + server.certificateSha256());
            serve(server); // until the application ends
        }
        // @end
    }

    private static void serve(S7PlusServer server) throws IOException {
        assertThat(server.certificateSha256()).hasSize(64);
        PlusWire.open(server.address()).close();
    }
}
