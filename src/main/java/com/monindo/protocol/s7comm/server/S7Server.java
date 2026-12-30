package com.monindo.protocol.s7comm.server;

import com.monindo.protocol.s7comm.CpuIdentity;
import com.monindo.protocol.s7comm.CpuState;
import com.monindo.protocol.s7comm.SystemStatusList;
import com.monindo.protocol.s7comm.codec.ModeTransitions;
import com.monindo.protocol.s7comm.codec.Pdu;
import com.monindo.protocol.s7comm.diagnostics.DiagnosticListener;
import com.monindo.protocol.s7comm.diagnostics.Statistics;
import com.monindo.protocol.s7comm.server.internal.Network;
import com.monindo.protocol.s7comm.server.internal.ServerContext;
import com.monindo.protocol.s7comm.support.AnomalyReports;
import com.monindo.protocol.s7comm.support.Diagnostics;
import com.monindo.protocol.s7comm.transport.EventLoop;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.Consumer;

/**
 * A server that S7 clients see as a CPU. It serves an {@link S7Memory}.
 *
 * <h2>Life cycle</h2>
 * <ol>
 * <li>{@link #builder(InetSocketAddress)} starts the configuration, and {@link Builder#build()} creates the server.</li>
 * <li>{@link #start()} opens the socket.</li>
 * <li>{@link #close()} closes the socket and every connection. Use a try-with-resources statement.</li>
 * </ol>
 * {@snippet class=JavadocSnippetsTest region=quick-start}
 *
 * <p>S7 clients use TCP port 102. On many systems, a program needs a permission to open a port under 1024.
 *
 * <h2>What clients can do</h2>
 * <ul>
 * <li>Read every area of the memory.</li>
 * <li>Write, set the clock, stop and start, only if the {@link AccessPolicy} allows it.</li>
 * <li>Read the identity, the operating state, the communication limits, the protection, the clock and the list of data
 *     blocks.</li>
 * </ul>
 * The server answers another service with the error 0x8104. It holds no program, so it gives and takes no blocks.
 *
 * <h2>Threads</h2>
 * The server is safe for use by many threads. The listeners run on the callback executor: one thread of the server, unless
 * {@link Builder#callbackExecutor(Executor)} gives another one. A listener that throws gives a
 * {@link com.monindo.protocol.s7comm.diagnostics.DiagnosticEvent.Type#HANDLER_ERROR HANDLER_ERROR} event and does not
 * stop the server.
 *
 * <p>S7comm does not authenticate clients. Use the server on a network that only trusted hosts can reach, and use
 * {@link Builder#allowPeers(IpNetwork)} to serve only known hosts.
 */
public final class S7Server implements AutoCloseable {

    private final InetSocketAddress bind;
    private final ServerContext context;
    private final ExecutorService ownCallbacks;
    private EventLoop loop;
    private Network network;
    private boolean closed;

    private S7Server(Builder b) {
        bind = b.bind;
        ownCallbacks = b.callbacks != null ? null : Executors.newSingleThreadExecutor(
                Thread.ofPlatform().name("s7comm-server-callback").daemon(true).factory());
        Executor callbacks = ownCallbacks != null ? ownCallbacks : b.callbacks;
        context = new ServerContext(new ServerContext.Config(b.memory.store(), b.policy, b.limits, b.allowed,
                b.identity, b.lists, b.handler == null ? null : b.handler::write, b.handlerTimeout,
                b.requests == null ? null : b.requests::request, b.requestTimeout, b.onWrite, b.onState, b.clock),
                new Diagnostics(b.listener, callbacks), callbacks, b.anomalyReports ? new AnomalyReports("server",
                S7Server.class, callbacks, AnomalyReports.systemLogger(), System::nanoTime) : null);
    }

    /**
     * Starts the configuration of a server.
     *
     * @param bind the local address. There is no default, because it says which networks reach the server. S7 clients use
     *             port 102; port 0 takes a free port
     * @return a builder with the default settings
     */
    public static Builder builder(InetSocketAddress bind) {
        return new Builder(bind);
    }

    /** The configuration of a server. */
    public static final class Builder {

        private final InetSocketAddress bind;
        private S7Memory memory = S7Memory.builder().build();
        private AccessPolicy policy = AccessPolicy.readOnly();
        private ServerLimits limits = ServerLimits.defaults();
        private final List<IpNetwork> allowed = new ArrayList<>();
        private final List<SystemStatusList> lists = new ArrayList<>();
        private CpuIdentity identity = new CpuIdentity("", "0.0.0", "", "s7comm-server", "s7comm-server", "", "");
        private WriteHandler handler;
        private Duration handlerTimeout = Duration.ofSeconds(1);
        private RequestHandler requests;
        private Duration requestTimeout = Duration.ofSeconds(1);
        private Consumer<WriteEvent> onWrite = e -> {
        };
        private Consumer<CpuState> onState = s -> {
        };
        private Clock clock = Clock.systemDefaultZone();
        private Executor callbacks;
        private boolean anomalyReports;
        private DiagnosticListener listener = e -> {
        };

        private Builder(InetSocketAddress bind) {
            this.bind = Objects.requireNonNull(bind, "bind");
        }

        /**
         * Sets the data that the server shows. Without it, the server has no data.
         *
         * @param newMemory the memory; the application keeps it and changes it at any time
         * @return this builder
         */
        public Builder memory(S7Memory newMemory) {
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
         * Replaces all bounds. The default is {@link ServerLimits#defaults()}.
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
         * for each block. The server closes a connection from another host at once.
         *
         * @param block an allowed address block
         * @return this builder
         */
        public Builder allowPeers(IpNetwork block) {
            allowed.add(Objects.requireNonNull(block, "block"));
            return this;
        }

        /**
         * Sets the identity that clients read. The default has no order number, and the name {@code s7comm-server}.
         *
         * @param newIdentity the identity; the order number has at most 20 characters, the other texts 32, and the
         *                    firmware is three numbers of 0 to 255 with points
         * @return this builder
         * @throws IllegalArgumentException if a text is too long, or the firmware has another form
         */
        public Builder identity(CpuIdentity newIdentity) {
            if (newIdentity.orderNumber().length() > 20 || !firmware(newIdentity.firmware())
                    || List.of(newIdentity.stationName(), newIdentity.moduleName(), newIdentity.moduleType(),
                            newIdentity.serialNumber(), newIdentity.copyright()).stream().anyMatch(s -> s.length() > 32)) {
                throw new IllegalArgumentException(
                        "the order number has at most 20 characters, the other texts 32, the firmware the form 1.2.3");
            }
            this.identity = newIdentity;
            return this;
        }

        private static boolean firmware(String text) {
            String[] n = text.split("\\.", -1);
            return n.length == 3 && List.of(n).stream().allMatch(s -> s.matches("[0-9]{1,3}")
                    && Integer.parseInt(s) <= 255);
        }

        /**
         * Adds a system status list. It replaces a list of the server that has the same identifier and index.
         *
         * @param list the list; its records must have one length
         * @return this builder
         * @throws IllegalArgumentException if the records do not have one length
         */
        public Builder statusList(SystemStatusList list) {
            if (list.records().stream().mapToInt(r -> r.length()).distinct().count() > 1) {
                throw new IllegalArgumentException("the records of a status list must have one length");
            }
            lists.add(list);
            return this;
        }

        /**
         * Sets the handler that decides each write before the server stores it and answers. The {@link AccessPolicy} must
         * still allow the write. By default there is no handler: the policy alone decides.
         *
         * @param newHandler the handler
         * @param timeout    how long the server waits for a decision before it refuses the write. Keep it shorter than the
         *                   timeout of the clients
         * @return this builder
         * @throws IllegalArgumentException if the timeout is 0 or less
         */
        public Builder writeHandler(WriteHandler newHandler, Duration timeout) {
            if (timeout.compareTo(Duration.ZERO) <= 0) {
                throw new IllegalArgumentException("the timeout must be positive");
            }
            this.handler = Objects.requireNonNull(newHandler, "handler");
            this.handlerTimeout = timeout;
            return this;
        }

        /**
         * Sets the handler that decides how the server answers each request, for the tests of a client. By default there is
         * no handler. It can refuse more than the {@link AccessPolicy}, never less.
         *
         * <p>The requests of one client that wait for a decision count for
         * {@link ServerLimits#parallelJobs() parallelJobs}.
         *
         * @param newHandler the handler
         * @param timeout    how long the server waits for a decision before it refuses the request
         * @return this builder
         * @throws IllegalArgumentException if the timeout is 0 or less
         */
        public Builder requestHandler(RequestHandler newHandler, Duration timeout) {
            if (timeout.compareTo(Duration.ZERO) <= 0) {
                throw new IllegalArgumentException("the timeout must be positive");
            }
            this.requests = Objects.requireNonNull(newHandler, "handler");
            this.requestTimeout = timeout;
            return this;
        }

        /**
         * Sets the listener for the writes of clients. The data is already in the memory. When 256 notifications wait
         * for a slow listener, the server drops the next ones and counts them as
         * {@link com.monindo.protocol.s7comm.diagnostics.DiagnosticEvent.Type#SECURITY_OVERLOAD SECURITY_OVERLOAD}.
         *
         * @param newListener the listener; it runs on the callback executor
         * @return this builder
         */
        public Builder onWrite(Consumer<WriteEvent> newListener) {
            this.onWrite = Objects.requireNonNull(newListener, "listener");
            return this;
        }

        /**
         * Sets the listener for a stop or a start that a client asks for and the policy allows. The server only changes
         * the state that it reports: the application decides what else happens.
         *
         * @param newListener receives the new state; it runs on the callback executor
         * @return this builder
         */
        public Builder onStateChange(Consumer<CpuState> newListener) {
            this.onState = Objects.requireNonNull(newListener, "listener");
            return this;
        }

        /**
         * Sets the clock that clients read. The default is the clock of the host in its time zone.
         *
         * @param newClock the clock, with its time zone
         * @return this builder
         */
        public Builder clock(Clock newClock) {
            this.clock = Objects.requireNonNull(newClock, "clock");
            return this;
        }

        /**
         * Sets the executor for the listeners. Without one, the server uses one thread of its own, so the listeners run
         * one at a time and in order. The server does not shut down an executor that you give.
         *
         * @param executor the executor
         * @return this builder
         */
        public Builder callbackExecutor(Executor executor) {
            this.callbacks = Objects.requireNonNull(executor, "executor");
            return this;
        }

        /**
         * Sets the receiver of the diagnostic events. Without a listener, the server only counts the events: see
         * {@link S7Server#statistics()}.
         *
         * @param diagnosticListener the listener; it runs on the callback executor
         * @return this builder
         */
        public Builder diagnostics(DiagnosticListener diagnosticListener) {
            this.listener = Objects.requireNonNull(diagnosticListener, "listener");
            return this;
        }

        /**
         * Turns the anomaly reports on. A message that the library refuses as malformed then gives one line on the
         * {@link System.Logger} named {@code com.monindo.protocol.s7comm.anomaly}: a link to open an issue, and the
         * message without its values, names and passwords. The library sends nothing: you decide whether to share the
         * line. The default is {@code false}.
         *
         * @param enabled {@code true} to log the reports
         * @return this builder
         */
        public Builder anomalyReports(boolean enabled) {
            this.anomalyReports = enabled;
            return this;
        }

        /**
         * Creates a server. It opens no socket.
         *
         * @return the server; call {@link S7Server#start()}
         */
        public S7Server build() {
            return new S7Server(this);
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
        EventLoop newLoop = EventLoop.start("s7comm-server-io", context.diagnostics());
        CompletableFuture<Network> opened = new CompletableFuture<>();
        newLoop.execute(() -> {
            try {
                opened.complete(Network.open(newLoop, context, bind));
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
     * Returns the operating state that clients read. It is {@link CpuState#RUN} at the start.
     *
     * @return the state
     */
    public CpuState state() {
        return context.state();
    }

    /**
     * Changes the operating state that clients read. The server continues to answer in every state.
     *
     * @param state the state; clients read {@link CpuState#UNKNOWN} as {@link CpuState#STOP}
     */
    public void state(CpuState state) {
        context.state(Objects.requireNonNull(state, "state"));
    }

    /**
     * Changes the operating state, and sends the message of a mode transition to every client, as some CPUs do.
     * {@link #state(CpuState)} changes the state without a message. Before {@link #start()}, there is no client to tell.
     *
     * @param state the new state
     * @throws IllegalArgumentException for {@link CpuState#DEFECTIVE} and {@link CpuState#UNKNOWN}: a CPU does not announce
     *                                  them
     */
    public synchronized void announce(CpuState state) {
        Pdu message = ModeTransitions.encode(state);
        context.state(state);
        if (network != null && !closed) {
            Network open = network;
            loop.execute(() -> open.announce(message));
        }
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
