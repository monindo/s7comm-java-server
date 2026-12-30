package com.monindo.protocol.s7comm.server.internal;

import com.monindo.protocol.s7comm.CpuState;
import com.monindo.protocol.s7comm.MalformedMessageException;
import com.monindo.protocol.s7comm.S7Area;
import com.monindo.protocol.s7comm.S7Data;
import com.monindo.protocol.s7comm.S7Value;
import com.monindo.protocol.s7comm.SessionSecurity;
import com.monindo.protocol.s7comm.codec.Cotp;
import com.monindo.protocol.s7comm.codec.Reader;
import com.monindo.protocol.s7comm.codec.Writer;
import com.monindo.protocol.s7comm.diagnostics.DiagnosticEvent;
import com.monindo.protocol.s7comm.plus.FrameTags;
import com.monindo.protocol.s7comm.plus.Identification;
import com.monindo.protocol.s7comm.plus.Ids;
import com.monindo.protocol.s7comm.plus.ItemAddress;
import com.monindo.protocol.s7comm.plus.Legitimation;
import com.monindo.protocol.s7comm.plus.Notification;
import com.monindo.protocol.s7comm.plus.PlusFrames;
import com.monindo.protocol.s7comm.plus.PlusMessage;
import com.monindo.protocol.s7comm.plus.PlusObject;
import com.monindo.protocol.s7comm.plus.PlusRequests;
import com.monindo.protocol.s7comm.plus.PlusValue;
import com.monindo.protocol.s7comm.plus.ReturnValue;
import com.monindo.protocol.s7comm.plus.SessionKeys;
import com.monindo.protocol.s7comm.plus.Vlq;
import com.monindo.protocol.s7comm.transport.EventLoop;
import com.monindo.protocol.s7comm.transport.TlsTunnel;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.Consumer;
import javax.net.ssl.SSLException;

/** One connection of an S7comm-plus client: COTP, TLS, the session and the services. Loop thread only. */
final class PlusPeer extends Connection {

    static final int LONGEST_TPDU = 1 << Cotp.TPDU_1024;
    private static final int LONGEST_REQUEST = 1 << 16;
    private static final int LOCAL_REFERENCE = 1;
    private static final String CALLED = "SIMATIC-ROOT-";
    private static final long FULL = 0;
    private static final long NOTHING = 4;
    private static final int MOST_ATTEMPTS = 3;
    private static final int MOST_REFERENCES = 1_000;
    private static final int TICKS = 255;
    private static final Duration SHORTEST_CYCLE = Duration.ofMillis(50);
    private static final Duration LONGEST_CYCLE = Duration.ofHours(1);
    private static final long NANOS = 1_000_000_000;

    private enum State { COTP, SSL, TLS, SESSION, SETUP, READY }

    /** Values that the client gets by itself. */
    private static final class Subscription {
        final List<PlusRequests.Reference> items;
        final Map<Long, SymbolStore.Slot> slots = new LinkedHashMap<>();
        /** The variables that the slots belong to. */
        SymbolStore store;
        final Map<Long, PlusValue> sent = new HashMap<>();
        final List<Long> errors = new ArrayList<>();
        Duration cycle;
        int counter;
        int credit;
        int tick;
        long sequence;
        /** The number that the client knows; 0 until the subscription is open. */
        long id;
        EventLoop.Timer timer;

        Subscription(List<PlusRequests.Reference> items) {
            this.items = items;
        }

        /** Finds the variables of the addresses. An address that leads to none, or to another one, is an error. */
        void bind(SymbolStore newStore) {
            store = newStore;
            slots.clear();
            errors.clear();
            for (PlusRequests.Reference i : items) {
                SymbolStore.Slot slot = newStore.slot(i.address());
                if (slot == null || SymbolStore.wrongCheck(i.address(), slot)) {
                    errors.add(i.reference());
                } else {
                    slots.put(i.reference(), slot);
                }
            }
        }
    }

    /** A write job while the application decides. */
    private final class Writing {
        final int version;
        final PlusMessage request;
        final SymbolStore store = context.store();
        final long integrity;
        final Map<Integer, ReturnValue> errors;
        final Map<Integer, SymbolStore.Slot> slots = new TreeMap<>();
        final Map<Integer, S7Value> values = new TreeMap<>();
        final List<PlusContext.Written> done = new ArrayList<>();
        EventLoop.Timer timer;

        Writing(int version, PlusMessage request, long integrity, Map<Integer, ReturnValue> errors) {
            this.version = version;
            this.request = request;
            this.integrity = integrity;
            this.errors = errors;
        }

        void decided(int item, boolean yes) {
            S7Value value = values.remove(item);
            if (value == null) {
                return; // Too late, or a second answer.
            }
            if (yes && store != context.store()) {
                errors.put(item, new ReturnValue(ReturnValue.WRONG_CHECK)); // Another program came during the decision.
            } else if (yes) {
                store(store, slots.get(item), value, done);
            } else {
                errors.put(item, new ReturnValue(ReturnValue.DENIED));
            }
            if (values.isEmpty()) {
                timer.cancel();
                tell(done);
                guarded(() -> {
                    writing = null;
                    answer(version, request, integrity, PlusRequests.itemsAnswer(null, errors));
                    while (writing == null && !waiting.isEmpty() && !tcp.isClosed()) {
                        message(waiting.remove());
                    }
                });
            }
        }
    }

    /** Code that handles octets of the client. */
    @FunctionalInterface
    private interface Step {
        void run() throws SSLException;
    }

    private final PlusContext context;
    private final PlusContext.Config config;
    private final EventLoop loop;
    private final Consumer<Connection> onClosed;
    private final Map<Long, Subscription> subscriptions = new HashMap<>();
    /** What the client asked while a decision is open. */
    private final Deque<PlusFrames.Message> waiting = new ArrayDeque<>();
    private Writing writing;
    private State state = State.COTP;
    private int maxTpdu;
    private Cotp.Joiner joiner;
    private PlusFrames.Joiner frames = new PlusFrames.Joiner(LONGEST_REQUEST);
    private TlsTunnel tls;
    private long session;
    private long container;
    private long reads;
    private long writes;
    private boolean trusted;
    private int attempts;
    private SessionSecurity security = SessionSecurity.TLS;
    private S7Data challenge;
    private S7Data sessionKey;
    /** The key that counts after the answer to its request. */
    private S7Data nextKey;
    private S7Data secret;

    PlusPeer(PlusContext context, EventLoop loop, InetSocketAddress address, Consumer<Connection> onClosed) {
        super(address);
        this.context = context;
        this.config = context.config();
        this.loop = loop;
        this.onClosed = onClosed;
        this.trusted = config.password() == null;
    }

    @Override
    boolean ready() {
        return state == State.READY;
    }

    @Override
    boolean subscribed() {
        return !subscriptions.isEmpty();
    }

    private void emit(DiagnosticEvent.Type type, String detail) {
        context.diagnostics().emit(type, address.toString(), detail);
    }

    @Override
    public void packet(S7Data packet) {
        guarded(() -> {
            switch (Cotp.decode(packet)) {
                case Cotp.Connect c -> connect(c);
                case Cotp.Disconnect d -> tcp.close("disconnect request");
                case Cotp.Data d -> {
                    if (joiner == null) {
                        throw new MalformedMessageException("data before the connection request");
                    }
                    S7Data octets = joiner.add(d);
                    if (octets != null) {
                        octets(octets);
                    }
                }
            }
        });
    }

    private void guarded(Step step) {
        try {
            step.run();
        } catch (MalformedMessageException e) {
            emit(DiagnosticEvent.Type.SECURITY_MALFORMED, e.getMessage());
            tcp.close("a message does not decode");
        } catch (SSLException e) {
            // For example a client that does not trust the certificate.
            emit(DiagnosticEvent.Type.NETWORK_ERROR, "TLS failed: " + e.getMessage());
            tcp.close("TLS failed");
        }
    }

    private void connect(Cotp.Connect c) {
        if (joiner != null || c.confirm()) {
            throw new MalformedMessageException("unexpected connection message");
        }
        if (!new String(c.called().bytes(), StandardCharsets.ISO_8859_1).startsWith(CALLED)) {
            emit(DiagnosticEvent.Type.SECURITY_REFUSED, "a client of another protocol; use S7Server for S7comm");
            tcp.close("another protocol");
            return;
        }
        joiner = new Cotp.Joiner(LONGEST_REQUEST);
        int size = c.tpduSize() == 0 ? 0 : Math.min(c.tpduSize(), Cotp.TPDU_1024);
        maxTpdu = Math.min(c.maxTpdu(), LONGEST_TPDU);
        state = State.SSL;
        tcp.send(new Cotp.Connect(true, c.source(), LOCAL_REFERENCE, size, c.calling(), c.called()).encode());
    }

    private void octets(S7Data octets) throws SSLException {
        S7Data clear = tls == null ? octets : tls.receive(octets);
        for (PlusFrames.Message m : frames.add(clear)) {
            if (tcp.isClosed()) {
                return;
            }
            if (writing == null) {
                message(m);
            } else if (waiting.size() < config.limits().parallelJobs()) {
                waiting.add(m);
            } else {
                emit(DiagnosticEvent.Type.SECURITY_OVERLOAD, "too many requests wait; see ServerLimits parallelJobs");
                tcp.close("too many requests wait");
            }
        }
    }

    private void message(PlusFrames.Message m) throws SSLException {
        PlusMessage request = PlusMessage.decode(m.open(sessionKey));
        if (m.version() == PlusFrames.EVENT || request.kind() != PlusMessage.REQUEST) {
            throw new MalformedMessageException("a request was expected");
        }
        request(m.version(), request);
    }

    private void sendOctets(S7Data octets) {
        for (S7Data tpdu : Cotp.split(octets, maxTpdu)) {
            tcp.send(tpdu);
        }
    }

    private void send(int version, S7Data message) throws SSLException {
        S7Data octets = sessionKey == null ? PlusFrames.encode(version, message)
                : FrameTags.encode(sessionKey, message, PlusFrames.FRAME_DATA);
        if (tls == null) {
            sendOctets(octets);
        } else {
            tls.send(octets);
        }
    }

    private void request(int version, PlusMessage q) throws SSLException {
        switch (state) {
            case SSL -> {
                if (q.function() != Ids.INIT_SSL) {
                    clear(version, q);
                    return;
                }
                if (!config.offersTls()) {
                    emit(DiagnosticEvent.Type.SECURITY_REFUSED, "a client with TLS; see S7PlusServer.Builder offerTls");
                    tcp.close("no TLS");
                    return;
                }
                send(version, q.answer(new Writer().zeros(PlusRequests.FILL + 1).data()).encode());
                state = State.TLS;
                tls = new TlsTunnel(config.tls(), this::sendOctets, () -> state = State.SESSION);
                frames = new PlusFrames.Joiner(LONGEST_REQUEST);
                tls.start();
            }
            case SESSION -> create(version, q);
            case SETUP -> setup(version, q);
            case READY -> service(version, q);
            default -> throw new MalformedMessageException("a request before TLS");
        }
    }

    /** Opens a session without TLS. */
    private void clear(int version, PlusMessage q) throws SSLException {
        if (config.weakest() == SessionSecurity.TLS) {
            emit(DiagnosticEvent.Type.SECURITY_REFUSED, "a client without TLS; see S7PlusServer.Builder weakestSecurity");
            tcp.close("a client without TLS");
            return;
        }
        security = SessionSecurity.SESSION_KEY; // Until the client continues without a key.
        create(version, q);
    }

    private void create(int version, PlusMessage q) throws SSLException {
        PlusRequests.Creation c = q.function() == Ids.CREATE_OBJECT ? PlusRequests.creation(q.body(), false) : null;
        if (c == null || c.object().type() != Ids.CLASS_SESSION) {
            throw new MalformedMessageException("a request before the session");
        }
        session = context.object();
        container = context.object();
        Map<Long, PlusValue> v = new LinkedHashMap<>();
        v.put(Ids.SYSTEM_VERSION, PlusValue.number(PlusValue.UDINT, 1));
        v.put(Ids.PROJECT_VERSION, PlusValue.number(PlusValue.UDINT, 1));
        v.put(Ids.DEVICE_TEXT, PlusValue.text(config.device()));
        Map<Long, PlusValue> attributes = new LinkedHashMap<>();
        if (security != SessionSecurity.TLS) {
            challenge = S7Data.of(context.random(Legitimation.CHALLENGE));
            attributes.put(Ids.NAME, PlusValue.text(config.pair().key().name()));
            attributes.put(Ids.CHALLENGE, PlusValue.octets(challenge));
        }
        attributes.put(Ids.SESSION_VERSION, PlusValue.struct(Ids.VERSION_STRUCT, v));
        PlusObject o = PlusObject.of(session, Ids.CLASS_SESSION, attributes);
        state = State.SETUP;
        send(version, q.answer(new Writer().octets(PlusRequests.createdAnswer(List.of(session, container), o))
                .zeros(PlusRequests.FILL).data()).encode());
    }

    private void setup(int version, PlusMessage q) throws SSLException {
        PlusRequests.Asked asked = q.function() == Ids.SET_MULTI && q.session() == session
                ? PlusRequests.asked(q.body(), true) : null;
        if (asked == null || asked.object() != session) {
            throw new MalformedMessageException("a request before the setup of the session");
        }
        PlusValue structure = asked.values().get(1);
        if (security != SessionSecurity.TLS) {
            if (structure != null && isSecurity(structure)) {
                nextKey = opened(structure);
                if (nextKey == null) {
                    tcp.close("wrong session key");
                    return;
                }
            } else if (config.weakest() == SessionSecurity.NONE) {
                security = SessionSecurity.NONE;
            } else {
                emit(DiagnosticEvent.Type.SECURITY_REFUSED,
                        "a client without a session key; see S7PlusServer.Builder weakestSecurity");
                tcp.close("a client without a session key");
                return;
            }
        }
        state = State.READY;
        emit(DiagnosticEvent.Type.CONNECTION_OPENED, switch (security) {
            case TLS -> "";
            case SESSION_KEY -> "without TLS";
            case NONE -> "without any protection";
        });
        send(version, q.answer(new Writer().octets(PlusRequests.itemsAnswer(null, Map.of())).zeros(PlusRequests.FILL)
                .data()).encode());
        changeKey();
    }

    private static boolean isSecurity(PlusValue v) {
        return v.type() == PlusValue.STRUCT && v.asStruct().members().containsKey(Ids.SECURITY_BOX);
    }

    /** The session key in a structure for the last challenge, or {@code null}. */
    private S7Data opened(PlusValue structure) {
        S7Data asked = challenge;
        challenge = null; // Each challenge is good for one answer.
        S7Data key = asked == null || !isSecurity(structure) ? null
                : SessionKeys.open(config.pair(), asked, structure.asStruct().members().get(Ids.SECURITY_BOX).asOctets());
        if (key == null) {
            emit(DiagnosticEvent.Type.SECURITY_REFUSED,
                    "wrong session key; the client needs the key of S7PlusServer.cpuPublicKey");
        }
        return key;
    }

    private void changeKey() {
        if (nextKey != null) {
            sessionKey = nextKey;
            nextKey = null;
        }
    }

    private void service(int version, PlusMessage q) throws SSLException {
        context.diagnostics().count(DiagnosticEvent.Type.REQUEST);
        if (q.session() != session) {
            throw new MalformedMessageException("a request for another session");
        }
        if (q.function() == Ids.DELETE_OBJECT && (q.body().length() <= PlusRequests.FILL + 1
                || new Reader(q.body()).u32() == session)) {
            tcp.close("the client ended the session");
            return;
        }
        long integrity = Ids.isRead(q.function()) ? reads++ : writes++;
        // With a session key, clients skip numbers: the answer follows the number in the request.
        integrity = sessionKey != null ? PlusRequests.integrity(q) : integrity + q.sequence() & 0xFFFF_FFFFL;
        S7Data body;
        try {
            body = body(version, q, integrity);
        } catch (MalformedMessageException e) {
            emit(DiagnosticEvent.Type.SECURITY_MALFORMED, e.getMessage());
            body = PlusRequests.resultAnswer(ReturnValue.WRONG_TYPE);
        }
        if (body != null) {
            answer(version, q, integrity, body);
        }
    }

    private void answer(int version, PlusMessage q, long integrity, S7Data body) throws SSLException {
        if (tcp.isClosed() || q.silent()) {
            return;
        }
        Writer w = new Writer().octets(body);
        if (q.function() != Ids.EXPLORE) {
            Vlq.u32(w, security == SessionSecurity.NONE ? 0 : integrity);
        }
        if (security != SessionSecurity.TLS || q.function() == Ids.GET_MULTI || q.function() == Ids.SET_MULTI) {
            w.zeros(PlusRequests.FILL);
        }
        send(version, (known(q.function()) ? q : new PlusMessage(q.kind(), Ids.ERROR, q.sequence(), session, 0, q.body()))
                .answer(w.data()).encode());
        changeKey();
        subscriptions.values().stream().filter(s -> s.sequence == 0).toList().forEach(this::notify);
    }

    private static boolean known(int function) {
        return switch (function) {
            case Ids.EXPLORE, Ids.GET_MULTI, Ids.SET_MULTI, Ids.GET_ATTRIBUTE, Ids.SET_VARIABLE, Ids.CREATE_OBJECT,
                    Ids.DELETE_OBJECT -> true;
            case Ids.SET_ATTRIBUTE -> true;
            default -> false;
        };
    }

    /** The answer, or {@code null} when it comes after a decision of the application. */
    private S7Data body(int version, PlusMessage q, long integrity) {
        return switch (q.function()) {
            case Ids.GET_ATTRIBUTE -> attribute(PlusRequests.single(q.body(), false));
            case Ids.SET_VARIABLE -> setAttribute(PlusRequests.single(q.body(), true));
            case Ids.SET_ATTRIBUTE -> sessionKey == null ? PlusRequests.resultAnswer(ReturnValue.NO_OBJECT)
                    : setAttribute(PlusRequests.sealed(q.body()));
            case Ids.EXPLORE -> trusted ? explore(new Reader(q.body()).u32(), integrity) : denied();
            case Ids.GET_MULTI -> trusted ? read(PlusRequests.asked(q.body(), false)) : denied();
            case Ids.SET_MULTI -> trusted ? write(version, q, integrity) : denied();
            case Ids.CREATE_OBJECT -> trusted ? subscribe(PlusRequests.creation(q.body(), security != SessionSecurity.NONE)) : denied();
            case Ids.DELETE_OBJECT -> delete(new Reader(q.body()).u32());
            default -> PlusRequests.resultAnswer(ReturnValue.NO_OBJECT);
        };
    }

    private S7Data denied() {
        emit(DiagnosticEvent.Type.SECURITY_REFUSED, "request without the password; see S7PlusServer.Builder password");
        return PlusRequests.resultAnswer(ReturnValue.DENIED);
    }

    private S7Data refuse(String what, String setting) {
        emit(DiagnosticEvent.Type.SECURITY_REFUSED, what + " refused; see AccessPolicy.Builder " + setting);
        return PlusRequests.resultAnswer(ReturnValue.DENIED);
    }

    private PlusValue value(long object, long attribute) {
        if (object == session && attribute == Ids.PROTECTION) {
            return PlusValue.number(PlusValue.UDINT, trusted ? FULL : NOTHING);
        }
        if (object == session && attribute == Ids.CHALLENGE) {
            challenge = S7Data.of(context.random(Legitimation.CHALLENGE));
            return PlusValue.octets(challenge);
        }
        if (!trusted) {
            return null;
        }
        if (object == Ids.IDENTIFICATION && attribute == Ids.RECORD_0) {
            return PlusValue.blob(Identification.encode(config.identity()));
        }
        if (object == Ids.CPU_COMMON && attribute == Ids.CLOCK) {
            Instant now = context.now();
            return PlusValue.number(PlusValue.TIMESTAMP, now.getEpochSecond() * NANOS + now.getNano());
        }
        return null;
    }

    private S7Data attribute(PlusRequests.Single q) {
        PlusValue v = value(q.object(), q.attribute());
        if (v == null) {
            return trusted ? PlusRequests.resultAnswer(ReturnValue.NO_OBJECT) : denied();
        }
        return PlusRequests.singleAnswer(v, sessionKey != null);
    }

    private S7Data setAttribute(PlusRequests.Single q) {
        if (q.object() == session && (q.attribute() == Ids.LEGACY_ANSWER || q.attribute() == Ids.NEW_ANSWER)) {
            return password(q);
        }
        if (sessionKey != null && q.object() == session && q.attribute() == Ids.ACTIVATION) {
            return PlusRequests.resultAnswer(0);
        }
        if (sessionKey != null && q.object() == session && q.attribute() == Ids.SECURITY) {
            nextKey = opened(q.value());
            return PlusRequests.resultAnswer(nextKey == null ? ReturnValue.WRONG_TYPE : 0);
        }
        if (!trusted) {
            return denied();
        }
        Subscription s = subscriptions.get(q.object());
        if (s != null && q.attribute() == Ids.CREDIT) {
            s.credit = (int) q.value().asNumber();
            return PlusRequests.resultAnswer(0);
        }
        if (q.object() == Ids.CPU_COMMON && q.attribute() == Ids.CLOCK) {
            long nanos = q.value().asNumber();
            if (!config.policy().allowsClock()) {
                return refuse("setting the clock", "allowClock");
            }
            if (nanos < 0) {
                return PlusRequests.resultAnswer(ReturnValue.WRONG_TYPE);
            }
            context.setClock(Instant.ofEpochSecond(nanos / NANOS, nanos % NANOS));
            return PlusRequests.resultAnswer(0);
        }
        if (q.object() == Ids.CPU_UNIT && q.attribute() == Ids.STATE_REQUEST) {
            return control(q.value().asNumber());
        }
        return PlusRequests.resultAnswer(ReturnValue.NO_OBJECT);
    }

    private S7Data control(long request) {
        if (request != 1 && request != 3) {
            return PlusRequests.resultAnswer(ReturnValue.WRONG_TYPE);
        }
        if (!config.policy().allowsControl()) {
            return refuse("stop or start", "allowControl");
        }
        CpuState next = request == 1 ? CpuState.STOP : CpuState.RUN;
        context.state(next);
        context.callbacks().tell(() -> config.onState().accept(next));
        return PlusRequests.resultAnswer(0);
    }

    private S7Data password(PlusRequests.Single q) {
        S7Data asked = challenge;
        challenge = null; // Each challenge is good for one answer.
        if (trusted || asked == null) {
            return PlusRequests.resultAnswer(trusted ? 0 : ReturnValue.WRONG_PASSWORD);
        }
        Legitimation.Form form = config.form();
        boolean right = false;
        if (sessionKey != null) {
            right = config.user().isEmpty() && q.attribute() == Ids.NEW_ANSWER && q.value().type() == PlusValue.BLOB
                    && config.checkPassword(p -> SessionKeys.proves(config.pair(), p, asked, sessionKey, q.value().asOctets()));
        } else if (security == SessionSecurity.NONE) {
            emit(DiagnosticEvent.Type.SECURITY_REFUSED, "a password in a session without protection");
        } else if (form == Legitimation.Form.LEGACY && q.attribute() == Ids.LEGACY_ANSWER) {
            right = config.checkPassword(p -> Legitimation.same(Legitimation.legacy(p, asked), q.value().asOctets()));
        } else if (form == Legitimation.Form.NEW && q.attribute() == Ids.NEW_ANSWER) {
            S7Data key = secret == null ? tls.export(Legitimation.LABEL, Legitimation.SECRET) : secret;
            right = key != null
                    && config.checkPassword(p -> Legitimation.proves(config.user(), p, asked, key, q.value().asOctets()));
            secret = key == null ? null : Legitimation.next(key);
        }
        if (right) {
            trusted = true;
            return PlusRequests.resultAnswer(0);
        }
        emit(DiagnosticEvent.Type.SECURITY_REFUSED, "wrong password");
        if (++attempts >= MOST_ATTEMPTS) {
            tcp.close("too many wrong passwords");
        }
        return PlusRequests.resultAnswer(ReturnValue.WRONG_PASSWORD);
    }

    private S7Data explore(long object, long integrity) {
        List<PlusObject> found = new ArrayList<>();
        if (object == Ids.PROGRAM) {
            PlusObject[] blocks = context.store().blocks().stream()
                    .map(b -> PlusObject.of(Ids.DATA_BLOCK + b.number(), Ids.CLASS_DATA_BLOCK,
                            Map.of(Ids.NAME, PlusValue.text(b.name()), Ids.BLOCK_NUMBER,
                                    PlusValue.number(PlusValue.UDINT, b.number()))))
                    .toArray(PlusObject[]::new);
            found.add(PlusObject.of(Ids.PROGRAM, Ids.CLASS_PROGRAM, Map.of(Ids.NAME, PlusValue.text("PLCProgram")), blocks));
        } else if (object == Ids.TYPES) {
            PlusObject[] types = context.store().tree().types().entrySet().stream()
                    .sorted(Map.Entry.comparingByKey())
                    .map(e -> new PlusObject(e.getKey(), Ids.CLASS_TYPE, Map.of(), e.getValue(), List.of()))
                    .toArray(PlusObject[]::new);
            found.add(PlusObject.of(Ids.TYPES, Ids.CLASS_TYPES, Map.of(Ids.NAME, PlusValue.text("")), types));
        } else if (object == Ids.CPU_UNIT) {
            long code = context.state() == CpuState.RUN ? 8 : 4;
            found.add(PlusObject.of(Ids.CPU_UNIT, Ids.CLASS_CPU_UNIT, Map.of(Ids.NAME, PlusValue.text("CPUexecUnit"), Ids.STATE,
                    PlusValue.struct(Ids.STATE_STRUCT, Map.of(Ids.STATE_MEMBER, PlusValue.number(PlusValue.DINT, code))))));
        } else {
            return PlusRequests.resultAnswer(ReturnValue.NO_OBJECT);
        }
        return PlusRequests.exploredAnswer(object, integrity, found);
    }

    private SymbolStore.Block block(long area) {
        return context.store().blocks().stream().filter(b -> Ids.DATA_BLOCK + b.number() == area).findFirst().orElse(null);
    }

    private S7Data read(PlusRequests.Asked q) {
        Map<Integer, PlusValue> values = new TreeMap<>();
        Map<Integer, ReturnValue> errors = new TreeMap<>();
        SymbolStore store = context.store();
        int item = 0;
        for (ItemAddress a : q.addresses()) {
            item++;
            SymbolStore.Slot slot = store.slot(a);
            SymbolStore.Block b = a.ids().equals(List.of(1L)) ? block(a.area()) : null;
            if (slot != null && SymbolStore.wrongCheck(a, slot)) {
                errors.put(item, new ReturnValue(ReturnValue.WRONG_CHECK));
            } else if (slot != null) {
                values.put(item, store.read(slot));
            } else if (b != null) {
                values.put(item, PlusValue.number(PlusValue.RID, b.type()));
            } else {
                errors.put(item, new ReturnValue(ReturnValue.NO_VARIABLE));
            }
        }
        return PlusRequests.itemsAnswer(values, errors);
    }

    private boolean writable(long area) {
        if (area == Ids.INPUTS) {
            return config.policy().allowsWrite(S7Area.INPUTS, 0);
        }
        if (area == Ids.OUTPUTS) {
            return config.policy().allowsWrite(S7Area.OUTPUTS, 0);
        }
        if (area == Ids.MARKERS) {
            return config.policy().allowsWrite(S7Area.MARKERS, 0);
        }
        return config.policy().allowsWrite(S7Area.DATA_BLOCK, (int) (area - Ids.DATA_BLOCK));
    }

    private void store(SymbolStore store, SymbolStore.Slot slot, S7Value value, List<PlusContext.Written> done) {
        store.store(slot, value);
        done.add(new PlusContext.Written(address, slot.name, value));
    }

    /** One notification for a request: a large array is not too much for a slow listener. */
    private void tell(List<PlusContext.Written> done) {
        if (!done.isEmpty()) {
            context.callbacks().tell(() -> done.forEach(config.onWrite()));
        }
    }

    private S7Data write(int version, PlusMessage request, long integrity) {
        PlusRequests.Asked q = PlusRequests.asked(request.body(), true);
        Map<Integer, ReturnValue> errors = new TreeMap<>();
        Writing w = new Writing(version, request, integrity, errors);
        int item = 0;
        for (ItemAddress a : q.addresses()) {
            item++;
            PlusValue v = q.values().get(item);
            if (v == null) {
                throw new MalformedMessageException("a write without a value");
            }
            SymbolStore.Slot slot = w.store.slot(a);
            S7Value value = slot == null ? null : SymbolStore.checked(slot, v);
            if (slot == null) {
                errors.put(item, new ReturnValue(ReturnValue.NO_VARIABLE));
            } else if (SymbolStore.wrongCheck(a, slot)) {
                errors.put(item, new ReturnValue(ReturnValue.WRONG_CHECK));
            } else if (!writable(a.area())) {
                emit(DiagnosticEvent.Type.SECURITY_REFUSED, "write refused; see AccessPolicy.Builder "
                        + (a.area() < Ids.DATA_BLOCK ? "allowArea" : "allowDataBlock"));
                errors.put(item, new ReturnValue(ReturnValue.DENIED));
            } else if (value == null) {
                errors.put(item, new ReturnValue(ReturnValue.WRONG_TYPE));
            } else if (config.decider() != null) {
                w.slots.put(item, slot);
                w.values.put(item, value);
            } else {
                store(w.store, slot, value, w.done);
            }
        }
        if (w.values.isEmpty()) {
            tell(w.done);
            return PlusRequests.itemsAnswer(null, errors);
        }
        writing = w;
        w.timer = loop.schedule(config.patience(), () -> {
            emit(DiagnosticEvent.Type.HANDLER_ERROR, "no decision in time; see S7PlusServer.Builder writeHandler");
            List.copyOf(w.values.keySet()).forEach(i -> w.decided(i, false));
        });
        w.slots.forEach((i, slot) -> ask(w, i, new PlusContext.Written(address, slot.name, w.values.get(i))));
        return null;
    }

    private void ask(Writing w, int item, PlusContext.Written event) {
        context.callbacks().call(() -> {
            CompletionStage<Boolean> decision;
            try {
                decision = config.decider().apply(event);
            } catch (RuntimeException e) {
                decide(w, item, null, e);
                return;
            }
            decision.whenComplete((yes, failure) -> decide(w, item, yes, failure));
        });
    }

    private void decide(Writing w, int item, Boolean yes, Throwable failure) {
        if (failure != null) {
            emit(DiagnosticEvent.Type.HANDLER_ERROR, "write handler failed: " + failure);
        }
        try {
            loop.execute(() -> w.decided(item, failure == null && Boolean.TRUE.equals(yes)));
        } catch (RejectedExecutionException e) {
            context.diagnostics().count(DiagnosticEvent.Type.HANDLER_ERROR); // The server is closed.
        }
    }

    private static PlusValue attribute(PlusObject o, long id) {
        PlusValue v = o.attributes().get(id);
        if (v == null) {
            throw new MalformedMessageException("a subscription without its attributes");
        }
        return v;
    }

    private S7Data subscribe(PlusRequests.Creation c) {
        if (c.parent() != container || c.object().type() != Ids.CLASS_SUBSCRIPTION
                || !c.object().attributes().containsKey(Ids.SUBSCRIPTION_ITEMS)) {
            return PlusRequests.resultAnswer(ReturnValue.NO_OBJECT);
        }
        if (subscriptions.size() >= config.limits().subscriptions()) {
            emit(DiagnosticEvent.Type.SECURITY_OVERLOAD, "too many; see ServerLimits subscriptions");
            return PlusRequests.resultAnswer(ReturnValue.TOO_MANY);
        }
        PlusValue list = attribute(c.object(), Ids.SUBSCRIPTION_ITEMS);
        List<PlusRequests.Reference> items = PlusRequests.references(list);
        if (items.size() > MOST_REFERENCES) {
            return PlusRequests.resultAnswer(ReturnValue.TOO_MANY);
        }
        Subscription s = new Subscription(items);
        s.bind(context.store());
        Duration asked = Duration.ofMillis(attribute(c.object(), Ids.SUBSCRIPTION_CYCLE).asNumber());
        s.cycle = asked.compareTo(SHORTEST_CYCLE) < 0 ? SHORTEST_CYCLE : asked.compareTo(LONGEST_CYCLE) > 0 ? LONGEST_CYCLE
                : asked;
        s.counter = (int) (list.asNumbers().get(0) >> 16 & 0xFF);
        s.credit = (int) attribute(c.object(), Ids.CREDIT).asNumber();
        s.id = context.object();
        subscriptions.put(s.id, s);
        return PlusRequests.createdAnswer(List.of(s.id), null);
    }

    private S7Data delete(long object) {
        Subscription s = subscriptions.remove(object);
        if (s == null) {
            return PlusRequests.resultAnswer(ReturnValue.NO_OBJECT);
        }
        if (s.timer != null) {
            s.timer.cancel();
        }
        return new Writer().u8(0).u32(object).data();
    }

    /** Sends what changed, and comes back after one cycle. */
    private void notify(Subscription s) {
        // Each answer comes here while the first message waits for credit: the subscription keeps one timer.
        if (s.timer != null) {
            s.timer.cancel();
            s.timer = null;
        }
        if (tcp.isClosed() || subscriptions.get(s.id) != s) {
            return;
        }
        s.timer = loop.schedule(s.cycle, () -> notify(s));
        if (s.credit >= 0 && s.tick == s.credit) {
            return; // The client did not follow yet. What changes is sent later.
        }
        SymbolStore store = context.store();
        boolean loaded = store != s.store;
        if (loaded) {
            s.bind(store);
        }
        Map<Long, PlusValue> changes = new LinkedHashMap<>();
        s.slots.forEach((reference, slot) -> {
            PlusValue now = store.read(slot);
            if (!now.equals(s.sent.get(reference))) {
                changes.put(reference, now);
            }
        });
        boolean first = s.sequence == 0;
        if (changes.isEmpty() && !first && !(loaded && !s.errors.isEmpty())) {
            return;
        }
        s.sent.putAll(changes);
        s.sequence++;
        s.tick = s.tick % TICKS + 1;
        try {
            send(security == SessionSecurity.NONE ? PlusFrames.V1 : PlusFrames.V2, new Notification(s.tick, s.sequence, s.counter, changes, first || loaded ? List.copyOf(s.errors) : List.of())
                    .encode(s.id));
        } catch (SSLException e) {
            tcp.close("TLS failed");
        }
    }

    @Override
    public void closed(String reason) {
        subscriptions.values().forEach(s -> {
            if (s.timer != null) {
                s.timer.cancel();
            }
        });
        subscriptions.clear();
        if (state == State.READY) {
            emit(DiagnosticEvent.Type.CONNECTION_CLOSED, reason);
        }
        onClosed.accept(this);
    }
}
