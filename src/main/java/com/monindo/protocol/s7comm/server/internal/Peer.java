package com.monindo.protocol.s7comm.server.internal;

import com.monindo.protocol.s7comm.MalformedMessageException;
import com.monindo.protocol.s7comm.S7Data;
import com.monindo.protocol.s7comm.codec.Cotp;
import com.monindo.protocol.s7comm.codec.Cyclic;
import com.monindo.protocol.s7comm.codec.Pdu;
import com.monindo.protocol.s7comm.codec.Setup;
import com.monindo.protocol.s7comm.codec.UserData;
import com.monindo.protocol.s7comm.diagnostics.DiagnosticEvent;
import com.monindo.protocol.s7comm.server.RequestDecision;
import com.monindo.protocol.s7comm.server.RequestEvent;
import com.monindo.protocol.s7comm.server.ServerLimits;
import com.monindo.protocol.s7comm.support.MessageRedaction;
import com.monindo.protocol.s7comm.transport.EventLoop;
import java.net.InetSocketAddress;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;

/** One connection of a client: COTP, the negotiation, and the choice of the service. Loop thread only. */
final class Peer extends Connection {

    /** The largest TPDU that the server takes and sends, as a power of two. */
    static final int TPDU = Cotp.TPDU_1024;
    private static final String TOO_MANY = "too many jobs wait; see ServerLimits parallelJobs";
    private static final int BAD_JOB = 0x8500;
    private static final int NO_RESOURCES = 0x8302;
    private static final int LOCAL_REFERENCE = 1;
    /** Octets of the parameters of a user-data request that follows no answer. */
    private static final int FIRST_REQUEST = 8;
    /** The smallest message length that a client can ask for. */
    private static final int SMALLEST_PDU = 128;

    private final ServerContext context;
    private final EventLoop loop;
    private final VariableService variables;
    private final CpuService cpu;
    private final Subscriptions subscriptions;
    private final Consumer<Connection> onClosed;
    private boolean connected;
    private int maxTpdu;
    /** What was granted; null before the negotiation. */
    private Setup granted;
    private Cotp.Joiner joiner;
    private int waiting;
    private boolean ended;
    /** The message in work, for the anomaly reports. */
    private S7Data handled = S7Data.empty();
    private MessageRedaction.Layer layer = MessageRedaction.Layer.COTP;

    Peer(ServerContext context, EventLoop loop, VariableService variables, InetSocketAddress address,
            Consumer<Connection> onClosed) {
        super(address);
        this.context = context;
        this.loop = loop;
        this.variables = variables;
        this.cpu = new CpuService(context, address.toString(), this::malformed);
        this.subscriptions = new Subscriptions(context, loop, address.toString(), this::send);
        this.onClosed = onClosed;
        this.joiner = new Cotp.Joiner(context.config().limits().pduLength());
    }

    @Override
    boolean subscribed() {
        return subscriptions.any();
    }

    @Override
    boolean ready() {
        return granted != null;
    }

    private void emit(DiagnosticEvent.Type type, String detail) {
        context.emit(type, address.toString(), detail);
    }

    private void malformed(MalformedMessageException e) {
        String detail = e.getMessage();
        if (context.reports() != null) {
            detail = context.reports().report(DiagnosticEvent.Type.SECURITY_MALFORMED, layer, handled, detail);
        }
        emit(DiagnosticEvent.Type.SECURITY_MALFORMED, detail);
    }

    @Override
    public void packet(S7Data packet) {
        handled = packet;
        layer = MessageRedaction.Layer.COTP;
        try {
            switch (Cotp.decode(packet)) {
                case Cotp.Connect c -> connect(c);
                case Cotp.Disconnect d -> tcp.close("disconnect request");
                case Cotp.Data d -> {
                    if (!connected) {
                        throw new MalformedMessageException("data before the connection request");
                    }
                    S7Data message = joiner.add(d);
                    if (message != null) {
                        handled = message;
                        layer = MessageRedaction.Layer.S7;
                        message(Pdu.decode(message));
                    }
                }
            }
        } catch (MalformedMessageException e) {
            malformed(e);
            tcp.close("a message does not decode");
        } catch (Throwable t) {
            if (t instanceof RuntimeException e && context.reports() != null) {
                context.reports().unexpected(layer, handled, e);
            }
            throw t; // The loop closes this connection.
        }
    }

    private void connect(Cotp.Connect c) {
        if (connected || c.confirm()) {
            throw new MalformedMessageException("unexpected connection message");
        }
        connected = true;
        int size = c.tpduSize() == 0 ? 0 : Math.min(c.tpduSize(), TPDU);
        maxTpdu = Math.min(c.maxTpdu(), 1 << TPDU);
        tcp.send(new Cotp.Connect(true, c.source(), LOCAL_REFERENCE, size, c.calling(), c.called()).encode());
    }

    private void send(Pdu pdu) {
        for (S7Data tpdu : Cotp.split(pdu.encode(), maxTpdu)) {
            tcp.send(tpdu);
        }
    }

    private static Pdu refuse(Pdu job, int error) {
        return job.answer(error, S7Data.empty(), S7Data.empty());
    }

    private void message(Pdu pdu) {
        if (pdu.type() != Pdu.JOB && pdu.type() != Pdu.USER_DATA) {
            emit(DiagnosticEvent.Type.SECURITY_UNMATCHED, "answer without a job");
            return;
        }
        if (pdu.type() == Pdu.JOB && pdu.function() == Pdu.SETUP) {
            negotiate(pdu);
            return;
        }
        if (granted == null) {
            throw new MalformedMessageException("a job before the negotiation");
        }
        context.diagnostics().count(DiagnosticEvent.Type.REQUEST);
        // A mode transition from a client asks for nothing.
        if (context.config().requests() == null || UserData.isModeTransition(pdu)) {
            serve(pdu, new Named());
        } else {
            ask(pdu);
        }
    }

    private void serve(Pdu pdu, Named named) {
        if (pdu.type() == Pdu.USER_DATA) {
            userData(pdu);
            return;
        }
        try {
            job(pdu, named);
        } catch (MalformedMessageException e) {
            malformed(e);
            send(refuse(pdu, BAD_JOB));
        }
    }

    private static RequestEvent.Kind kind(Pdu pdu) {
        if (pdu.type() == Pdu.USER_DATA) {
            return RequestEvent.Kind.OTHER;
        }
        return switch (pdu.function()) {
            case Pdu.READ -> RequestEvent.Kind.READ;
            case Pdu.WRITE -> RequestEvent.Kind.WRITE;
            case Pdu.STOP, Pdu.PROGRAM_INVOCATION -> RequestEvent.Kind.CONTROL;
            default -> RequestEvent.Kind.OTHER;
        };
    }

    /** Asks the application how to answer. */
    private void ask(Pdu pdu) {
        if (waiting >= granted.called()) {
            emit(DiagnosticEvent.Type.SECURITY_OVERLOAD, TOO_MANY);
            send(refuse(pdu, NO_RESOURCES));
            return;
        }
        RequestEvent.Kind kind = kind(pdu);
        Named named;
        try {
            named = kind == RequestEvent.Kind.READ || kind == RequestEvent.Kind.WRITE ? new Named(pdu) : new Named();
        } catch (MalformedMessageException e) {
            malformed(e);
            send(refuse(pdu, BAD_JOB));
            return;
        }
        RequestEvent event = new RequestEvent(address, kind, named.addresses());
        S7Data message = handled;
        waiting++;
        CompletableFuture<RequestDecision> decision = new CompletableFuture<>();
        EventLoop.Timer timer = loop.schedule(context.config().requestTimeout(), () -> decision.completeExceptionally(
                new TimeoutException("no decision in time; see S7Server.Builder requestHandler")));
        decision.whenComplete((d, failure) -> {
            timer.cancel();
            waiting--;
            if (!ended) {
                handled = message;
                layer = MessageRedaction.Layer.S7;
                decided(pdu, named, d, failure);
            }
        });
        context.call(() -> {
            try {
                context.config().requests().apply(event).whenComplete((d, failure) -> onLoop(() -> {
                    if (failure != null) {
                        decision.completeExceptionally(failure);
                    } else {
                        decision.complete(d);
                    }
                }));
            } catch (RuntimeException e) {
                onLoop(() -> decision.completeExceptionally(e));
            }
        });
    }

    private void onLoop(Runnable step) {
        try {
            loop.execute(step);
        } catch (RejectedExecutionException e) {
            context.diagnostics().count(DiagnosticEvent.Type.HANDLER_ERROR); // The server is closed.
        }
    }

    private void proceed(Pdu pdu, Named named) {
        try {
            serve(pdu, named);
        } catch (MalformedMessageException e) {
            malformed(e);
            tcp.close("a message does not decode");
        }
    }

    private void decided(Pdu pdu, Named named, RequestDecision decision, Throwable failure) {
        if (decision instanceof RequestDecision.Codes c && c.codes().size() == named.addresses().size()) {
            named.decide(c.codes());
            proceed(pdu, named);
            return;
        }
        switch (decision) {
            case RequestDecision.Proceed p -> proceed(pdu, named);
            case RequestDecision.JobError e -> send(refuse(pdu, e.error()));
            case RequestDecision.Silence s -> {
                // The client waits until its time-out.
            }
            case RequestDecision.Close c -> tcp.close("closed by the request handler");
            case null, default -> {
                emit(DiagnosticEvent.Type.HANDLER_ERROR, "request handler failed: " + (failure != null ? failure
                        : "the decision does not fit the request"));
                send(refuse(pdu, NO_RESOURCES));
            }
        }
    }

    @Override
    void announce(Pdu message) {
        if (granted != null) {
            send(message);
        }
    }

    private void job(Pdu job, Named named) {
        switch (job.function()) {
            case Pdu.READ -> send(variables.read(job, granted.pduLength(), named));
            case Pdu.WRITE -> {
                if (waiting >= granted.called()) {
                    emit(DiagnosticEvent.Type.SECURITY_OVERLOAD, TOO_MANY);
                    send(refuse(job, NO_RESOURCES));
                    return;
                }
                waiting++;
                try {
                    variables.write(job, address, named, answer -> {
                        waiting--;
                        send(answer);
                    });
                } catch (MalformedMessageException e) {
                    waiting--;
                    throw e;
                }
            }
            case Pdu.STOP, Pdu.PROGRAM_INVOCATION -> send(cpu.control(job));
            default -> send(refuse(job, CpuService.NOT_AVAILABLE));
        }
    }

    private void userData(Pdu pdu) {
        if (UserData.isModeTransition(pdu)) {
            emit(DiagnosticEvent.Type.SECURITY_UNEXPECTED, "mode transition from a client");
            return;
        }
        UserData request = UserData.decode(pdu);
        // One common client sends its requests with the type of an indication. A client has no indication to send.
        if (request.kind() != UserData.REQUEST && request.kind() != UserData.INDICATION) {
            emit(DiagnosticEvent.Type.SECURITY_UNEXPECTED, "user data that is not a request");
            return;
        }
        if (request.group() == Cyclic.GROUP) {
            UserData answer;
            try {
                answer = subscriptions.answer(request, granted.pduLength());
            } catch (MalformedMessageException e) {
                malformed(e);
                answer = Subscriptions.malformed(request);
            }
            send(answer.pdu(pdu.reference()));
            return;
        }
        // The short form follows no answer, so its sequence number means nothing. Some clients do not send 0.
        UserData asked = pdu.parameters().length() == FIRST_REQUEST
                ? UserData.request(request.group(), request.subfunction(), request.data()) : request;
        send(cpu.answer(asked, granted.pduLength()).pdu(pdu.reference()));
    }

    private void negotiate(Pdu job) {
        Setup asked = Setup.decode(job.parameters());
        if (asked.pduLength() < SMALLEST_PDU) {
            throw new MalformedMessageException("a message length of " + asked.pduLength() + " is too small");
        }
        ServerLimits limits = context.config().limits();
        boolean first = granted == null;
        granted = new Setup(jobs(asked.calling(), limits), jobs(asked.called(), limits),
                Math.min(asked.pduLength(), limits.pduLength()));
        joiner = new Cotp.Joiner(granted.pduLength());
        if (first) {
            emit(DiagnosticEvent.Type.CONNECTION_OPENED, "");
        }
        send(job.answer(0, granted.encode(), S7Data.empty()));
    }

    private static int jobs(int asked, ServerLimits limits) {
        return Math.clamp(asked, 1, limits.parallelJobs());
    }

    @Override
    public void closed(String reason) {
        ended = true;
        subscriptions.close();
        if (granted != null) {
            emit(DiagnosticEvent.Type.CONNECTION_CLOSED, reason);
        }
        onClosed.accept(this);
    }
}
