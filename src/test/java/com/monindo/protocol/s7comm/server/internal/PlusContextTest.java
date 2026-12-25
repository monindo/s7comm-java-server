package com.monindo.protocol.s7comm.server.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.monindo.protocol.s7comm.SessionSecurity;
import com.monindo.protocol.s7comm.kb.Requirement;
import java.util.List;
import org.junit.jupiter.api.Test;

/** What the connections share. */
class PlusContextTest {

    private final char[] copy = "secret".toCharArray();
    private final PlusContext.Config config = new PlusContext.Config(null, null, null, List.of(), null, "", null, "",
            () -> copy, null, null, null, null, null, SessionSecurity.TLS, true, null);

    @Test
    @Requirement("SEC-SECRET-001")
    void clearsTheCopyOfThePasswordAfterEachCheck() {
        assertThat(config.checkPassword(p -> "secret".equals(new String(p)))).isTrue();
        assertThat(copy).containsOnly('\0');
    }

    @Test
    @Requirement("SEC-SECRET-001")
    void clearsTheCopyOfThePasswordAfterACheckThatFails() {
        assertThatThrownBy(() -> config.checkPassword(p -> {
            throw new IllegalStateException("no");
        })).isInstanceOf(IllegalStateException.class);
        assertThat(copy).containsOnly('\0');
    }
}
