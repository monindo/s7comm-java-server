package com.monindo.protocol.s7comm.server.docs;

import static org.assertj.core.api.Assertions.assertThat;

import com.monindo.protocol.s7comm.docs.ModuleChecks;
import java.io.IOException;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** The JPMS boundary of s7comm-server. */
class ModuleDescriptorTest {

    @Test
    void onlyTheApiIsExported() throws IOException {
        var d = ModuleChecks.descriptor("com.monindo.protocol.s7comm.server");
        assertThat(ModuleChecks.exports(d)).isEqualTo(Map.of("com.monindo.protocol.s7comm.server", Set.of(),
                "com.monindo.protocol.s7comm.server.plus", Set.of()));
        ModuleChecks.closedAndPackagesComplete(d, Set.of("java.base", "com.monindo.protocol.s7comm.common"));
    }
}
