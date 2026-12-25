package com.monindo.protocol.s7comm.server.internal;

import com.monindo.protocol.s7comm.codec.Pdu;
import com.monindo.protocol.s7comm.diagnostics.DiagnosticEvent;
import com.monindo.protocol.s7comm.server.IpNetwork;
import com.monindo.protocol.s7comm.server.ServerLimits;
import com.monindo.protocol.s7comm.support.Diagnostics;
import com.monindo.protocol.s7comm.transport.EventLoop;
import com.monindo.protocol.s7comm.transport.FramedTcp;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.StandardSocketOptions;
import java.nio.channels.SelectionKey;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BiFunction;
import java.util.function.Consumer;

/** The listening socket and the connections of one server. Loop thread only. */
public final class Network implements EventLoop.Handler {

    private static final Duration SWEEP = Duration.ofMillis(100);
    private static final int MAX_PENDING_SEND = 1 << 18;
    private static final int PACKET_OVERHEAD = 64;
    /** Accepts that may fail one after the other before the listener rests, for example without file descriptors. */
    private static final int ACCEPT_FAILURES = 8;

    private final EventLoop loop;
    private final Settings settings;
    private final Diagnostics diagnostics;
    private final ServerSocketChannel listener;
    private final InetSocketAddress local;
    /** The connections, and when each one was accepted. */
    private final Map<Connection, Long> peers = new LinkedHashMap<>();
    private int acceptFailures;

    /**
     * What the network needs from a server.
     *
     * @param diagnostics  the diagnostics
     * @param limits       the bounds
     * @param allowed      the hosts that are served; empty for all
     * @param setting      the setting that has these hosts, for the diagnostics
     * @param packetOctets the longest packet
     * @param pendingOctets the most octets that wait for a slow client
     * @param connections  makes the state of a connection, with what to call at its end
     */
    record Settings(Diagnostics diagnostics, ServerLimits limits, List<IpNetwork> allowed, String setting,
            int packetOctets, int pendingOctets,
            BiFunction<InetSocketAddress, Consumer<Connection>, Connection> connections) {
    }

    private Network(EventLoop loop, Settings settings, ServerSocketChannel listener) throws IOException {
        this.loop = loop;
        this.settings = settings;
        this.diagnostics = settings.diagnostics();
        this.listener = listener;
        this.local = (InetSocketAddress) listener.getLocalAddress();
    }

    /**
     * Binds the socket. Call on the loop thread.
     *
     * @param loop    the loop that owns the sockets
     * @param context the shared state of the server
     * @param bind    the local address
     * @return the network, serving
     * @throws IOException if the socket cannot be opened or bound
     */
    public static Network open(EventLoop loop, ServerContext context, InetSocketAddress bind) throws IOException {
        VariableService variables = new VariableService(context, loop);
        ServerLimits limits = context.config().limits();
        return open(loop, new Settings(context.diagnostics(), limits, context.config().allowed(),
                "S7Server.Builder allowPeers", Math.max(limits.pduLength(), 1 << Peer.TPDU), MAX_PENDING_SEND,
                (remote, closed) -> new Peer(context, loop, variables, remote, closed)), bind);
    }

    static Network open(EventLoop loop, Settings settings, InetSocketAddress bind) throws IOException {
        ServerSocketChannel channel = ServerSocketChannel.open();
        boolean ok = false;
        try {
            channel.configureBlocking(false);
            channel.setOption(StandardSocketOptions.SO_REUSEADDR, true);
            channel.bind(bind);
            Network n = new Network(loop, settings, channel);
            loop.register(channel, SelectionKey.OP_ACCEPT, n);
            loop.schedule(SWEEP, n::sweep);
            ok = true;
            return n;
        } finally {
            if (!ok) {
                channel.close();
            }
        }
    }

    /** {@return the address of the socket} */
    public InetSocketAddress address() {
        return local;
    }

    @Override
    public void abort(String reason) {
        close();
    }

    /** Takes one connection. A failure concerns that connection only. */
    @Override
    public void ready(SelectionKey key) {
        SocketChannel channel;
        try {
            channel = listener.accept();
            acceptFailures = 0;
        } catch (IOException e) {
            diagnostics.count(DiagnosticEvent.Type.NETWORK_ERROR);
            if (++acceptFailures >= ACCEPT_FAILURES) {
                rest(key, e);
            }
            return;
        }
        if (channel == null) {
            return;
        }
        boolean ok = false;
        try {
            ok = admit(channel);
        } catch (IOException e) {
            // Usually a peer that already closed its side.
            diagnostics.count(DiagnosticEvent.Type.NETWORK_ERROR);
        } finally {
            if (!ok) {
                discard(channel);
            }
        }
    }

    /** The socket stays ready while accept fails: wait, so that the loop does not spin. */
    private void rest(SelectionKey accepting, IOException cause) {
        acceptFailures = 0;
        diagnostics.emit(DiagnosticEvent.Type.NETWORK_ERROR, "", "accept failed: " + cause.getMessage());
        accepting.interestOps(0);
        loop.schedule(SWEEP, () -> {
            if (accepting.isValid()) {
                accepting.interestOps(SelectionKey.OP_ACCEPT);
            }
        });
    }

    private void discard(SocketChannel channel) {
        try {
            channel.close();
        } catch (IOException e) {
            diagnostics.count(DiagnosticEvent.Type.NETWORK_ERROR);
        }
    }

    private boolean admit(SocketChannel channel) throws IOException {
        InetSocketAddress remote = (InetSocketAddress) channel.getRemoteAddress();
        InetAddress from = remote.getAddress();
        ServerLimits limits = settings.limits();
        var allowed = settings.allowed();
        String refusal = null;
        if (!allowed.isEmpty() && allowed.stream().noneMatch(n -> n.contains(from))) {
            refusal = "peer outside " + settings.setting();
        } else if (peers.size() >= limits.connections()) {
            refusal = "too many; see ServerLimits connections";
        } else if (peers.keySet().stream().filter(p -> p.address.getAddress().equals(from)).count()
                >= limits.connectionsPerPeer()) {
            refusal = "too many; see ServerLimits connectionsPerPeer";
        }
        if (refusal != null) {
            diagnostics.emit(DiagnosticEvent.Type.SECURITY_REFUSED, remote.toString(), "connection refused: " + refusal);
            return false;
        }
        Connection peer = settings.connections().apply(remote, peers::remove);
        // A client with a subscription can be silent for a long time: this finds the ones that are gone.
        channel.setOption(StandardSocketOptions.SO_KEEPALIVE, true);
        peer.tcp = FramedTcp.accepted(loop, channel, new FramedTcp.Bounds(
                settings.packetOctets() + PACKET_OVERHEAD, settings.pendingOctets(),
                limits.partialTimeout()), peer);
        peers.put(peer, System.nanoTime());
        return true;
    }

    private void sweep() {
        // First, so that a failure below does not end the sweeps.
        loop.schedule(SWEEP, this::sweep);
        long now = System.nanoTime();
        ServerLimits limits = settings.limits();
        for (Map.Entry<Connection, Long> e : new ArrayList<>(peers.entrySet())) {
            Connection p = e.getKey();
            if (!p.ready() && now - e.getValue() > limits.handshakeTimeout().toNanos()) {
                diagnostics.emit(DiagnosticEvent.Type.SECURITY_REFUSED, p.address.toString(),
                        "no negotiation in time; see ServerLimits handshakeTimeout");
                p.tcp.close("no negotiation in time");
            } else if (!p.subscribed() && now - p.tcp.lastReceivedNanos() > limits.idleTimeout().toNanos()) {
                p.tcp.close("idle; see ServerLimits idleTimeout");
            }
        }
    }

    /**
     * Sends a message to every client.
     *
     * @param message the message
     */
    public void announce(Pdu message) {
        List.copyOf(peers.keySet()).forEach(p -> p.announce(message));
    }

    /** Closes the socket and the connections. */
    public void close() {
        for (Connection p : List.copyOf(peers.keySet())) {
            p.tcp.close("the server is closed");
        }
        try {
            listener.close();
        } catch (IOException e) {
            diagnostics.count(DiagnosticEvent.Type.NETWORK_ERROR);
        }
    }
}
