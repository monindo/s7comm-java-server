package com.monindo.protocol.s7comm.server.plus;

import com.monindo.protocol.s7comm.S7Value;
import java.net.InetSocketAddress;

/**
 * A write of a client: of one variable, or of one element of an array.
 *
 * @param client the address of the client
 * @param name   the variable, with its indexes if it is an element of an array
 * @param value  the new value
 */
public record SymbolWrite(InetSocketAddress client, String name, S7Value value) {
}
