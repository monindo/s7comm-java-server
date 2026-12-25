package com.monindo.protocol.s7comm.server;

import com.monindo.protocol.s7comm.S7Address;
import com.monindo.protocol.s7comm.S7Data;
import java.net.InetSocketAddress;

/**
 * A write of a client.
 *
 * <p>A client names octets, not variables. The address is one bit with the type
 * {@link com.monindo.protocol.s7comm.S7Type#BOOL BOOL}, or a run of octets with the type
 * {@link com.monindo.protocol.s7comm.S7Type#BYTE BYTE}, or timers or counters. Use {@link #touches(S7Address)} to find
 * the variables that the write changes.
 *
 * @param client  the address of the client
 * @param address what the client writes
 * @param data    the new octets; one octet, 0 or 1, for a bit
 */
public record WriteEvent(InetSocketAddress client, S7Address address, S7Data data) {

    /**
     * Tells whether the write changes a part of a variable.
     *
     * @param variable the address of the variable
     * @return {@code true} if both have an octet in common, or the same bit when both are bits
     */
    public boolean touches(S7Address variable) {
        if (address.area() != variable.area() || address.dataBlock() != variable.dataBlock()) {
            return false;
        }
        return first(address) < end(variable) && first(variable) < end(address);
    }

    /** The first bit, or the first timer or counter. */
    private static long first(S7Address a) {
        return a.area().numbered() ? a.start() : a.start() * 8L + a.bit();
    }

    private static long end(S7Address a) {
        long length = a.area().numbered() || a.type() == com.monindo.protocol.s7comm.S7Type.BOOL ? a.count()
                : a.octets() * 8L;
        return first(a) + length;
    }
}
