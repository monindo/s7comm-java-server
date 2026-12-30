package com.monindo.protocol.s7comm.server.plus;

import com.monindo.protocol.s7comm.CpuIdentity;
import com.monindo.protocol.s7comm.CpuState;
import com.monindo.protocol.s7comm.SessionSecurity;
import com.monindo.protocol.s7comm.diagnostics.DiagnosticListener;
import com.monindo.protocol.s7comm.diagnostics.Statistics;
import com.monindo.protocol.s7comm.plus.CpuKey;
import com.monindo.protocol.s7comm.plus.CpuKeyPair;
import com.monindo.protocol.s7comm.plus.Legitimation;
import com.monindo.protocol.s7comm.server.AccessPolicy;
import com.monindo.protocol.s7comm.server.IpNetwork;
import com.monindo.protocol.s7comm.server.ServerLimits;
import com.monindo.protocol.s7comm.server.internal.Network;
import com.monindo.protocol.s7comm.server.internal.PlusContext;
import com.monindo.protocol.s7comm.server.internal.SelfSigned;
import com.monindo.protocol.s7comm.support.Diagnostics;
import com.monindo.protocol.s7comm.transport.EventLoop;
import com.monindo.protocol.s7comm.transport.TlsTunnel;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.Consumer;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLEngine;

/**
 * A server that S7comm-plus clients see as an S7-1500 with optimized data blocks. It serves a {@link SymbolMemory} over
 * TLS. {@link Builder#weakestSecurity(SessionSecurity)} also permits old clients, which have no TLS.
 *
 * <h2>Life cycle</h2>
 * <ol>
 * <li>{@link #builder(InetSocketAddress)} starts the configuration, and {@link Builder#build()} creates the server.</li>
 * <li>{@link #start()} opens the socket.</li>
 * <li>{@link #close()} closes the socket and every connection. Use a try-with-resources statement.</li>
 * </ol>
 * {@snippet class=PlusSnippetsTest region=server}
 *
 * <h2>What clients can do</h2>
 * <ul>
 * <li>List the data blocks and the variables, read them, and subscribe to them.</li>
 * <li>Read the identity, the operating state and the clock.</li>
 * <li>Write, set the clock, stop and start, only if the {@link AccessPolicy} allows it.</li>
 * </ul>
 * Without {@link Builder#password(char[])}, every client that reaches the server can read. The server refuses addresses,
 * blocks, alarms and every other service.
 *
 * <h2>Threads</h2>
 * The server is safe for use by many threads. The listeners run on the callback executor: one thread of the server, unless
 * {@link Builder#callbackExecutor(Executor)} gives another one.
 *
 * <p>One port serves one protocol. For S7comm, start a {@link com.monindo.protocol.s7comm.server.S7Server} on another
 * port or address.
 */
public final class S7PlusServer implements AutoCloseable {

    private final InetSocketAddress bind;
    private final PlusContext context;
    private final String certificate;
    private final CpuKeyPair pair;
    private final ExecutorService ownCallbacks;
    private EventLoop loop;
    private Network network;
    private boolean closed;

    private S7PlusServer(Builder b) {
        bind = b.bind;
        KeyStore store = b.keys;
        char[] password = b.password == null ? null : b.password.clone();
        char[] keyPassword = b.keyPassword;
        try {
            if (store == null) {
                keyPassword = new char[] {'s', '7'}; // The store never leaves this program.
                store = selfSignedCertificate(b.certificateName, keyPassword);
            }
            KeyManagerFactory f = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
            f.init(store, keyPassword);
            SSLContext tls = SSLContext.getInstance("TLS");
            tls.init(f.getKeyManagers(), null, null);
            certificate = fingerprint(store);
            pair = b.weakest == SessionSecurity.TLS ? null
                    : CpuKeyPair.generate(Math.max(CpuKey.family(b.device()), CpuKey.S7_1500));
            ownCallbacks = b.callbacks != null ? null : Executors.newSingleThreadExecutor(
                    Thread.ofPlatform().name("s7plus-server-callback").daemon(true).factory());
            Executor callbacks = ownCallbacks != null ? ownCallbacks : b.callbacks;
            context = new PlusContext(new PlusContext.Config(b.memory.store(), b.policy, b.limits, b.allowed,
                    b.identity, b.device(), () -> engine(tls), b.user, password == null ? null : password::clone,
                    w -> b.onWrite.accept(new SymbolWrite(w.client(), w.name(), w.value())),
                    b.handler == null ? null : w -> b.handler.write(new SymbolWrite(w.client(), w.name(), w.value())),
                    b.handlerTimeout, b.onState, b.clock,
                    b.weakest, b.offersTls, pair),
                    new Diagnostics(b.listener, callbacks), callbacks);
        } catch (GeneralSecurityException e) {
            throw new IllegalArgumentException("the certificate cannot be used: " + e.getMessage(), e);
        }
    }

    private static void checkName(String name) {
        if (!name.matches("[A-Za-z0-9.:-]{1,64}")) {
            throw new IllegalArgumentException("the name must be a host name or an IP address");
        }
    }

    private static SSLEngine engine(SSLContext tls) {
        SSLEngine e = tls.createSSLEngine();
        e.setUseClientMode(false);
        e.setEnabledProtocols(new String[] {"TLSv1.3", "TLSv1.2"});
        return e;
    }

    private static String fingerprint(KeyStore store) throws GeneralSecurityException {
        for (String alias : java.util.Collections.list(store.aliases())) {
            if (store.isKeyEntry(alias)) {
                return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                        .digest(store.getCertificate(alias).getEncoded()));
            }
        }
        throw new GeneralSecurityException("the store has no key");
    }

    /**
     * Makes a key, and a certificate that signs itself. It is valid for ten years. Keep the store, and give it to
     * {@link Builder#certificate(KeyStore, char[])}: then clients trust the same certificate after each start.
     *
     * @param name     a host name or an IP address
     * @param password protects the key in the store
     * @return a PKCS #12 store with one key entry
     * @throws IllegalArgumentException if the name is not 1 to 64 letters, digits, points, colons and hyphens
     */
    public static KeyStore selfSignedCertificate(String name, char[] password) {
        checkName(name);
        Instant now = Instant.now();
        try {
            return SelfSigned.create(name, now.minus(Duration.ofDays(1)), now.plus(Duration.ofDays(3650)), password);
        } catch (GeneralSecurityException | IOException e) {
            throw new IllegalStateException("this Java cannot make a certificate", e);
        }
    }

    /**
     * Starts the configuration of a server.
     *
     * @param bind the local address. There is no default, because it says which networks reach the server. Clients use port
     *             102; port 0 takes a free port
     * @return a builder with the default settings
     */
    public static Builder builder(InetSocketAddress bind) {
        return new Builder(bind);
    }

    /** The configuration of a server. */
    public static final class Builder {

        private static final int LONGEST_ORDER = 20;
        private static final int LONGEST_SERIAL = 16;

        private final InetSocketAddress bind;
        private SymbolMemory memory = SymbolMemory.builder().build();
        private AccessPolicy policy = AccessPolicy.readOnly();
        private ServerLimits limits = ServerLimits.defaults();
        private final List<IpNetwork> allowed = new ArrayList<>();
        private CpuIdentity identity = new CpuIdentity("", "0.0.0", "", "s7comm-server", "s7comm-server", "", "");
        private KeyStore keys;
        private char[] keyPassword;
        private String certificateName = "s7comm-server";
        private SessionSecurity weakest = SessionSecurity.TLS;
        private boolean offersTls = true;
        private String user = "";
        private char[] password;
        private Consumer<SymbolWrite> onWrite = e -> {
        };
        private SymbolWriteHandler handler;
        private Duration handlerTimeout = Duration.ofSeconds(1);
        private Consumer<CpuState> onState = s -> {
        };
        private Clock clock = Clock.systemUTC();
        private Executor callbacks;
        private DiagnosticListener listener = e -> {
        };

        private Builder(InetSocketAddress bind) {
            this.bind = Objects.requireNonNull(bind, "bind");
        }

        /**
         * Sets the variables that the server shows. Without them, the server has no variable.
         *
         * @param newMemory the memory; the application keeps it and changes it at any time
         * @return this builder
         */
        public Builder memory(SymbolMemory newMemory) {
            this.memory = Objects.requireNonNull(newMemory, "memory");
            return this;
        }

        /**
         * Sets what clients may change. The default, {@link AccessPolicy#readOnly()}, refuses every change.
         *
         * @param newPolicy the policy
         * @return this builder
         */
        public Builder policy(AccessPolicy newPolicy) {
            this.policy = Objects.requireNonNull(newPolicy, "policy");
            return this;
        }

        /**
         * Replaces all bounds. The default is {@link ServerLimits#defaults()}. {@link ServerLimits#pduLength()} has no
         * effect here. {@link ServerLimits#parallelJobs()} bounds the requests that wait for a decision of the write handler.
         *
         * @param newLimits the bounds
         * @return this builder
         */
        public Builder limits(ServerLimits newLimits) {
            this.limits = Objects.requireNonNull(newLimits, "limits");
            return this;
        }

        /**
         * Restricts the clients. Without any block, the server serves every host that reaches its address. Call it once
         * for each block.
         *
         * @param block an allowed address block
         * @return this builder
         */
        public Builder allowPeers(IpNetwork block) {
            allowed.add(Objects.requireNonNull(block, "block"));
            return this;
        }

        /**
         * Sets the identity that clients read. Clients choose the form of the password by the order number and the firmware.
         *
         * @param newIdentity the identity; the order number has at most 20 characters, the serial number 16, and the
         *                    firmware is three numbers of 0 to 255 with points
         * @return this builder
         * @throws IllegalArgumentException if a text is too long, or the firmware has another form
         */
        public Builder identity(CpuIdentity newIdentity) {
            if (newIdentity.orderNumber().length() > LONGEST_ORDER || newIdentity.serialNumber().length() > LONGEST_SERIAL
                    || newIdentity.orderNumber().contains(";")
                    || !newIdentity.firmware().matches("(25[0-5]|2[0-4]\\d|1?\\d?\\d)(\\.(25[0-5]|2[0-4]\\d|1?\\d?\\d)){2}")) {
                throw new IllegalArgumentException(
                        "the order number has at most 20 characters, the serial number 16, the firmware the form 1.2.3");
            }
            this.identity = newIdentity;
            return this;
        }

        private String device() {
            return "1;" + identity.orderNumber() + ";V" + identity.firmware().substring(0, identity.firmware().lastIndexOf('.'));
        }

        /**
         * Sets the key and the certificate of the server. Without them, the server makes a new certificate that signs itself
         * each time that it is built: clients must then trust another one after each start. See
         * {@link S7PlusServer#selfSignedCertificate}.
         *
         * @param store    a store with one key entry
         * @param password the password of the key
         * @return this builder
         */
        public Builder certificate(KeyStore store, char[] password) {
            this.keys = Objects.requireNonNull(store, "store");
            this.keyPassword = password.clone();
            return this;
        }

        /**
         * Sets the name in the certificate that the server makes. The default is {@code s7comm-server}. It has no effect with
         * {@link #certificate}.
         *
         * @param name a host name or an IP address
         * @return this builder
         * @throws IllegalArgumentException if the name is not 1 to 64 letters, digits, points, colons and hyphens
         */
        public Builder certificateName(String name) {
            checkName(name);
            this.certificateName = name;
            return this;
        }

        /**
         * Sets the weakest protection of a session that the server accepts. The default is {@link SessionSecurity#TLS}, and
         * the server refuses clients without it.
         *
         * <p>{@link SessionSecurity#SESSION_KEY} permits clients that know only old firmware. Everybody on the network can then
         * read the values. Such a client needs the {@linkplain S7PlusServer#cpuPublicKey() public key} of the server.
         * {@link SessionSecurity#NONE} permits every client.
         *
         * @param security the weakest protection
         * @return this builder
         */
        public Builder weakestSecurity(SessionSecurity security) {
            this.weakest = Objects.requireNonNull(security, "security");
            return this;
        }

        /**
         * Sets whether the server offers TLS. The default is {@code true}. Without TLS the server behaves as old firmware: use
         * it to test a client only.
         *
         * @param offers {@code false} to refuse TLS; {@link #weakestSecurity(SessionSecurity)} must then permit another way
         * @return this builder
         * @see #build()
         */
        public Builder offerTls(boolean offers) {
            this.offersTls = offers;
            return this;
        }

        /**
         * Asks clients for a password before they can read. The default asks for none.
         *
         * @param newPassword the password, copied
         * @return this builder
         * @throws IllegalArgumentException if the password is empty
         * @see #build()
         */
        public Builder password(char[] newPassword) {
            return credentials("", newPassword);
        }

        /**
         * Asks clients for a user name and a password before they can read.
         *
         * @param newUser     the user name; only the identity of an S7-1500 from V3.1 or an S7-1200 from V4.7 permits one
         * @param newPassword the password, copied
         * @return this builder
         * @throws IllegalArgumentException if the password is empty
         * @see #build()
         */
        public Builder credentials(String newUser, char[] newPassword) {
            if (newPassword.length == 0) {
                throw new IllegalArgumentException("the password is empty");
            }
            this.user = Objects.requireNonNull(newUser, "user");
            this.password = newPassword.clone();
            return this;
        }

        /**
         * Lets the application decide each write that the policy allows, before the client gets its answer. While a decision is
         * open, the next requests of the same client wait.
         * {@snippet class=JavadocSnippetsTest region=symbol-write-handler}
         *
         * @param newHandler the handler; it runs on the callback executor
         * @param timeout    the longest time of a decision; the server refuses the write after it. Choose less than the timeout of
         *                   the clients
         * @return this builder
         * @throws IllegalArgumentException if the timeout is 0 or less
         */
        public Builder writeHandler(SymbolWriteHandler newHandler, Duration timeout) {
            if (timeout.compareTo(Duration.ZERO) <= 0) {
                throw new IllegalArgumentException("the timeout must be positive");
            }
            this.handler = Objects.requireNonNull(newHandler, "handler");
            this.handlerTimeout = timeout;
            return this;
        }

        /**
         * Sets the listener for the writes of clients. The value is already in the memory. When 256 notifications wait for a
         * slow listener, the server drops the next ones and counts them as
         * {@link com.monindo.protocol.s7comm.diagnostics.DiagnosticEvent.Type#SECURITY_OVERLOAD SECURITY_OVERLOAD}.
         *
         * @param newListener the listener; it runs on the callback executor
         * @return this builder
         */
        public Builder onWrite(Consumer<SymbolWrite> newListener) {
            this.onWrite = Objects.requireNonNull(newListener, "listener");
            return this;
        }

        /**
         * Sets the listener for a stop or a start that a client asks for and the policy allows. The server only changes the
         * state that it reports.
         *
         * @param newListener receives the new state; it runs on the callback executor
         * @return this builder
         */
        public Builder onStateChange(Consumer<CpuState> newListener) {
            this.onState = Objects.requireNonNull(newListener, "listener");
            return this;
        }

        /**
         * Sets the clock that clients read. The default is the clock of the host.
         *
         * @param newClock the clock
         * @return this builder
         */
        public Builder clock(Clock newClock) {
            this.clock = Objects.requireNonNull(newClock, "clock");
            return this;
        }

        /**
         * Sets the executor for the listeners. The server does not shut it down.
         *
         * @param executor the executor
         * @return this builder
         */
        public Builder callbackExecutor(Executor executor) {
            this.callbacks = Objects.requireNonNull(executor, "executor");
            return this;
        }

        /**
         * Sets the receiver of the diagnostic events. Without a listener, the server only counts the events.
         *
         * @param diagnosticListener the listener; it runs on the callback executor
         * @return this builder
         */
        public Builder diagnostics(DiagnosticListener diagnosticListener) {
            this.listener = Objects.requireNonNull(diagnosticListener, "listener");
            return this;
        }

        /**
         * Creates a server. It opens no socket.
         *
         * @return the server; call {@link S7PlusServer#start()}
         * @throws IllegalArgumentException if the certificate cannot be used
         * @throws IllegalStateException    if clients cannot give the password: the {@link #identity(CpuIdentity) identity}
         *                                  is not that of a CPU with a known form of password, it permits no user name, or
         *                                  its form needs Java 25;
         *                                  or no way is left to open a session
         */
        public S7PlusServer build() {
            if (!offersTls && weakest == SessionSecurity.TLS) {
                throw new IllegalStateException("a server without TLS serves nobody; see weakestSecurity");
            }
            if (password != null) {
                Legitimation.Form form = Legitimation.form(device());
                boolean old = weakest != SessionSecurity.TLS && CpuKey.family(device()) >= 0 && user.isEmpty();
                if (form == Legitimation.Form.NONE && !old) {
                    throw new IllegalStateException("a password needs the identity of an S7-1500 from V2.9 or an S7-1200 from"
                            + " V4.3; see identity, or weakestSecurity for older firmware");
                }
                if ((!offersTls || form == Legitimation.Form.LEGACY) && !user.isEmpty()) {
                    throw new IllegalStateException("this identity permits no user name; set the password alone");
                }
                if (offersTls && form == Legitimation.Form.NEW && !TlsTunnel.canExport()) {
                    throw new IllegalStateException("the password form of this identity needs Java 25; use an identity with an"
                            + " older firmware, for example 2.9.0 of an S7-1500");
                }
            }
            return new S7PlusServer(this);
        }
    }

    /**
     * Opens the socket and serves clients. A second call does nothing.
     *
     * @throws IOException           if the address is in use, or the program may not open it
     * @throws IllegalStateException if the server is closed
     */
    public synchronized void start() throws IOException {
        if (closed) {
            throw new IllegalStateException("the server is closed");
        }
        if (network != null) {
            return;
        }
        EventLoop newLoop = EventLoop.start("s7plus-server-io", context.diagnostics());
        CompletableFuture<Network> opened = new CompletableFuture<>();
        newLoop.execute(() -> {
            try {
                opened.complete(context.open(newLoop, bind));
            } catch (IOException | RuntimeException e) {
                opened.completeExceptionally(e);
            }
        });
        try {
            network = opened.join();
            loop = newLoop;
        } catch (CompletionException e) {
            newLoop.close();
            if (e.getCause() instanceof IOException io) {
                throw io;
            }
            throw new IOException("the server did not start: " + e.getCause().getMessage(), e.getCause());
        }
    }

    /**
     * Returns the local address of the socket. After a start with port 0, it has the real port.
     *
     * @return the address
     * @throws IllegalStateException before {@link #start()}
     */
    public synchronized InetSocketAddress address() {
        if (network == null) {
            throw new IllegalStateException("call start() first");
        }
        return network.address();
    }

    /**
     * Returns the SHA-256 of the certificate. Give it to the clients, so that they can trust the server.
     *
     * @return 64 hexadecimal digits
     */
    public String certificateSha256() {
        return certificate;
    }

    /**
     * Returns the public key of the server for clients without TLS. The server makes a new one each time that it is built.
     *
     * @return the key in the form of {@code S7PlusClient.Builder.cpuPublicKey}, or an empty text if the server accepts only
     *         TLS
     * @see Builder#weakestSecurity(SessionSecurity)
     */
    public String cpuPublicKey() {
        return pair == null ? "" : pair.key().text();
    }

    /**
     * Returns the operating state that clients read. It is {@link CpuState#RUN} at the start.
     *
     * @return the state
     */
    public CpuState state() {
        return context.state();
    }

    /**
     * Replaces the variables, as the download of a program does in a CPU. The connections stay open. A client that uses an
     * address of the old program gets an error if the address has a checksum and now leads to another variable. Without a
     * checksum, the client gets the other variable: the same can happen with a CPU.
     *
     * <p>An open subscription goes on with the same addresses. No test on a CPU shows what a CPU does with it. A write that
     * waits for a {@linkplain Builder#writeHandler decision} is refused.
     *
     * @param memory the new variables
     */
    public void load(SymbolMemory memory) {
        context.load(memory.store());
    }

    /**
     * Changes the operating state that clients read. The server continues to answer in every state.
     *
     * @param state the state; clients read every state but {@link CpuState#RUN} as {@link CpuState#STOP}
     */
    public void state(CpuState state) {
        context.state(Objects.requireNonNull(state, "state"));
    }

    /**
     * Returns the number of diagnostic events of each type.
     *
     * @return a snapshot
     */
    public Statistics statistics() {
        return context.diagnostics().statistics();
    }

    /** Closes the socket and every connection, and stops the threads of the server. A second call does nothing. */
    @Override
    public synchronized void close() {
        if (closed) {
            return;
        }
        closed = true;
        if (loop != null) {
            try {
                loop.execute(network::close);
            } catch (RejectedExecutionException e) {
                // The thread of the server ended by itself, and said so: it closed the socket and the connections.
            }
            loop.close();
        }
        if (ownCallbacks != null) {
            ownCallbacks.shutdown();
        }
    }
}
