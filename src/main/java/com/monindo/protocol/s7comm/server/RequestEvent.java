package com.monindo.protocol.s7comm.server;

import com.monindo.protocol.s7comm.S7Address;
import java.net.InetSocketAddress;
import java.util.List;

/**
 * A request of a client, before the server answers it. The negotiation of the connection gives no event.
 *
 * @param client    the address of the client
 * @param kind      what the client wants
 * @param addresses what a read or a write names, in order. As in {@link WriteEvent}, a client names octets, not variables:
 *                  the type is {@code BOOL}, {@code BYTE}, {@code TIMER} or {@code COUNTER}. An address that cannot exist
 *                  is not in the list, and the server refuses it. The list is empty for the other kinds
 */
public record RequestEvent(InetSocketAddress client, Kind kind, List<S7Address> addresses) {

    /** The kinds of requests. */
    public enum Kind {
        /** A read of variables. */
        READ,
        /** A write of variables. */
        WRITE,
        /** A stop or a start of the CPU. */
        CONTROL,
        /** Another service, for example the identity, the clock or the blocks. */
        OTHER
    }

    /** Copies the list. */
    public RequestEvent {
        addresses = List.copyOf(addresses);
    }
}
