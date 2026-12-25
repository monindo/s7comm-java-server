package com.monindo.protocol.s7comm.server.internal;

import com.monindo.protocol.s7comm.codec.Pdu;
import com.monindo.protocol.s7comm.transport.FramedTcp;
import java.net.InetSocketAddress;

/** What the network knows about one connection of a client. Loop thread only. */
abstract class Connection implements FramedTcp.Listener {

    final InetSocketAddress address;
    FramedTcp tcp;

    Connection(InetSocketAddress address) {
        this.address = address;
    }

    /** {@return {@code true} when the client can send requests} */
    abstract boolean ready();

    /** Sends a message that the client did not ask for, if its protocol has it. */
    void announce(Pdu message) {
        // S7comm-plus has no such message.
    }

    /** {@return {@code true} if the client waits for messages, and can be silent} */
    abstract boolean subscribed();
}
