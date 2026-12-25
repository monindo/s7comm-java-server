package com.monindo.protocol.s7comm.server.internal;

import com.monindo.protocol.s7comm.CpuIdentity;
import com.monindo.protocol.s7comm.CpuState;
import com.monindo.protocol.s7comm.SessionSecurity;
import com.monindo.protocol.s7comm.plus.CpuKeyPair;
import com.monindo.protocol.s7comm.plus.Legitimation;
import com.monindo.protocol.s7comm.server.AccessPolicy;
import com.monindo.protocol.s7comm.server.IpNetwork;
import com.monindo.protocol.s7comm.server.ServerLimits;
import com.monindo.protocol.s7comm.support.Diagnostics;
import com.monindo.protocol.s7comm.transport.EventLoop;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;
import javax.net.ssl.SSLEngine;

/** What the connections of one S7comm-plus server share. */
public final class PlusContext {

    private static final int MAX_PENDING_SEND = 1 << 22;

    /**
     * The configuration.
     *
     * @param first    the variables at the start
     * @param policy   what clients may change
     * @param limits   the bounds
     * @param allowed  the hosts that are served; empty for all
     * @param identity the identity
     * @param device   the text that tells the order number and the firmware
     * @param tls      makes an engine for each connection
     * @param user     the user name, or an empty text
     * @param password gives a copy of the password; {@code null} without one
     * @param onWrite  tells the writes
     * @param decider  decides each write, or {@code null}
     * @param patience the longest time of a decision
     * @param onState  tells a stop or a start
     * @param clock    the clock
     * @param weakest  the weakest protection of a session that is served
     * @param offersTls {@code false} to refuse TLS, as old firmware does
     * @param pair     the key pair for sessions with a session key, or {@code null}
     */
    public record Config(SymbolStore first, AccessPolicy policy, ServerLimits limits, List<IpNetwork> allowed,
            CpuIdentity identity, String device, Supplier<SSLEngine> tls, String user, Supplier<char[]> password,
            Consumer<Written> onWrite, Function<Written, CompletionStage<Boolean>> decider, Duration patience,
            Consumer<CpuState> onState, Clock clock,
            SessionSecurity weakest, boolean offersTls, CpuKeyPair pair) {

        /** Copies the list. */
        public Config {
            allowed = List.copyOf(allowed);
        }

        Legitimation.Form form() {
            return Legitimation.form(device);
        }

        /**
         * Checks an answer against the password, and clears the copy that the check used.
         *
         * @param check takes the password; it must not keep it
         * @return the result of the check
         */
        boolean checkPassword(Predicate<char[]> check) {
            char[] copy = password.get();
            try {
                return check.test(copy);
            } finally {
                Arrays.fill(copy, '\0');
            }
        }
    }

    /**
     * A write of one value.
     *
     * @param client the client
     * @param name   the variable
     * @param value  the value
     */
    public record Written(InetSocketAddress client, String name, com.monindo.protocol.s7comm.S7Value value) {
    }

    private final Config config;
    private final Diagnostics diagnostics;
    private final Callbacks callbacks;
    private final SecureRandom random = new SecureRandom();
    private final AtomicReference<SymbolStore> store;
    private volatile CpuState state = CpuState.RUN;
    private volatile Duration clockOffset = Duration.ZERO;
    private long nextObject = 0x7000_0380L;

    /**
     * The shared state of a server.
     *
     * @param config      the configuration
     * @param diagnostics the diagnostics
     * @param callbacks   the executor of the listeners
     */
    public PlusContext(Config config, Diagnostics diagnostics, Executor callbacks) {
        this.config = config;
        this.store = new AtomicReference<>(config.first());
        this.diagnostics = diagnostics;
        this.callbacks = new Callbacks(diagnostics, callbacks);
    }

    /**
     * Binds the socket. Call on the loop thread.
     *
     * @param loop the loop that owns the sockets
     * @param bind the local address
     * @return the network, serving
     * @throws IOException if the socket cannot be opened or bound
     */
    public Network open(EventLoop loop, InetSocketAddress bind) throws IOException {
        return Network.open(loop, new Network.Settings(diagnostics, config.limits(), config.allowed(),
                "S7PlusServer.Builder allowPeers", PlusPeer.LONGEST_TPDU, MAX_PENDING_SEND,
                (remote, closed) -> new PlusPeer(this, loop, remote, closed)), bind);
    }

    /** {@return the variables of now. Take them once for each request} */
    SymbolStore store() {
        return store.get();
    }

    /**
     * Replaces the variables, as a download of a program does.
     *
     * @param newStore the variables
     */
    public void load(SymbolStore newStore) {
        store.set(newStore);
    }

    Config config() {
        return config;
    }

    Callbacks callbacks() {
        return callbacks;
    }

    /** {@return the operating state that the server reports} */
    public CpuState state() {
        return state;
    }

    /**
     * Changes the operating state that the server reports.
     *
     * @param newState the state
     */
    public void state(CpuState newState) {
        this.state = newState;
    }

    /** {@return the diagnostics} */
    public Diagnostics diagnostics() {
        return diagnostics;
    }

    Instant now() {
        return config.clock().instant().plus(clockOffset);
    }

    void setClock(Instant time) {
        clockOffset = Duration.between(config.clock().instant(), time);
    }

    /** A number for a session or a subscription. Loop thread only. */
    long object() {
        long id = nextObject;
        nextObject = nextObject == 0x7FFF_BFFFL ? 0x7000_0380L : nextObject + 1;
        return id;
    }

    byte[] random(int octets) {
        byte[] b = new byte[octets];
        random.nextBytes(b);
        return b;
    }
}
