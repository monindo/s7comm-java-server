package com.monindo.protocol.s7comm.server.internal;

import com.monindo.protocol.s7comm.CpuIdentity;
import com.monindo.protocol.s7comm.CpuState;
import com.monindo.protocol.s7comm.ReturnCode;
import com.monindo.protocol.s7comm.SystemStatusList;
import com.monindo.protocol.s7comm.diagnostics.DiagnosticEvent;
import com.monindo.protocol.s7comm.server.AccessPolicy;
import com.monindo.protocol.s7comm.server.IpNetwork;
import com.monindo.protocol.s7comm.server.RequestDecision;
import com.monindo.protocol.s7comm.server.RequestEvent;
import com.monindo.protocol.s7comm.server.ServerLimits;
import com.monindo.protocol.s7comm.server.WriteEvent;
import com.monindo.protocol.s7comm.support.AnomalyReports;
import com.monindo.protocol.s7comm.support.Diagnostics;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Executor;
import java.util.function.Consumer;
import java.util.function.Function;

/** What the connections of one server share. */
public final class ServerContext {

    /**
     * The configuration.
     *
     * @param store          the memory
     * @param policy         what clients may change
     * @param limits         the bounds
     * @param allowed        the networks of the clients; empty for all
     * @param identity       the identity of the CPU
     * @param lists          more status lists
     * @param handler        decides writes, or {@code null}
     * @param handlerTimeout the time limit of the handler
     * @param requests       decides requests, or {@code null}
     * @param requestTimeout the time limit of this decision
     * @param onWrite        told after a write
     * @param onState        told after a stop or a start
     * @param clock          the clock of the host
     */
    public record Config(Store store, AccessPolicy policy, ServerLimits limits, List<IpNetwork> allowed,
            CpuIdentity identity, List<SystemStatusList> lists,
            Function<WriteEvent, CompletionStage<ReturnCode>> handler, Duration handlerTimeout,
            Function<RequestEvent, CompletionStage<RequestDecision>> requests, Duration requestTimeout,
            Consumer<WriteEvent> onWrite, Consumer<CpuState> onState, Clock clock) {

        /** Copies the lists. */
        public Config {
            allowed = List.copyOf(allowed);
            lists = List.copyOf(lists);
        }
    }

    private final Config config;
    private final Diagnostics diagnostics;
    private final Callbacks callbacks;
    private final AnomalyReports reports;
    private final LocalDateTime started;
    private volatile CpuState state = CpuState.RUN;
    private volatile Duration clockOffset = Duration.ZERO;

    /**
     * The shared state of a server.
     *
     * @param config      the configuration
     * @param diagnostics the diagnostics
     * @param callbacks   the executor of the listeners
     * @param reports     the anomaly reports, or {@code null} when they are off
     */
    public ServerContext(Config config, Diagnostics diagnostics, Executor callbacks, AnomalyReports reports) {
        this.reports = reports;
        this.config = config;
        this.diagnostics = diagnostics;
        this.callbacks = new Callbacks(diagnostics, callbacks);
        this.started = LocalDateTime.now(config.clock());
    }

    Config config() {
        return config;
    }

    /** {@return the diagnostics} */
    public Diagnostics diagnostics() {
        return diagnostics;
    }

    AnomalyReports reports() {
        return reports;
    }

    LocalDateTime started() {
        return started;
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

    LocalDateTime now() {
        return LocalDateTime.now(config.clock()).plus(clockOffset);
    }

    void setClock(LocalDateTime time) {
        clockOffset = Duration.between(LocalDateTime.now(config.clock()), time);
    }

    void emit(DiagnosticEvent.Type type, String peer, String detail) {
        diagnostics.emit(type, peer, detail);
    }

    /** Tells a listener of the application. */
    void tell(Runnable listener) {
        callbacks.tell(listener);
    }

    /** Runs code of the application on the callback executor. */
    void call(Runnable code) {
        callbacks.call(code);
    }
}
