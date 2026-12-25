package com.monindo.protocol.s7comm.server.internal;

import com.monindo.protocol.s7comm.ReturnCode;
import com.monindo.protocol.s7comm.S7Address;
import com.monindo.protocol.s7comm.S7Area;
import com.monindo.protocol.s7comm.S7Data;
import com.monindo.protocol.s7comm.codec.Item;
import com.monindo.protocol.s7comm.codec.Pdu;
import com.monindo.protocol.s7comm.codec.Range;
import com.monindo.protocol.s7comm.codec.Variables;
import java.util.ArrayList;
import java.util.List;

/** The addresses that a job names, and what a request handler decided for each one. */
final class Named {

    private final List<S7Address> addresses = new ArrayList<>();
    /** For each item, the position of its first address, or -1 when it has none. */
    private final List<Integer> first = new ArrayList<>();
    private List<ReturnCode> codes = List.of();

    /** No addresses, and no decision. */
    Named() {
        // Each item is then decided by the server alone.
    }

    /** The addresses of a read or a write. */
    Named(Pdu job) {
        for (Item i : Variables.items(job)) {
            int from = addresses.size();
            try {
                List<S7Address> l = i.ranges().isEmpty() ? List.of(VariableService.address(i)) : i.ranges().stream()
                        .map(r -> S7Address.octets(S7Area.DATA_BLOCK, r.db(), r.start(), r.octets())).toList();
                addresses.addAll(l);
                first.add(from);
            } catch (IllegalArgumentException | IllegalStateException e) {
                first.add(-1); // No CPU has this address.
            }
        }
    }

    List<S7Address> addresses() {
        return addresses;
    }

    void decide(List<ReturnCode> decided) {
        codes = decided;
    }

    /** What the handler decided for an item of one address. */
    ReturnCode code(int item) {
        return codes.isEmpty() || first.get(item) < 0 ? ReturnCode.SUCCESS : codes.get(first.get(item));
    }

    /** The content of an item of the short form, with the refusals of the handler. */
    S7Data ranges(int item, List<Range> ranges, S7Data content) {
        if (codes.isEmpty() || first.get(item) < 0) {
            return content;
        }
        List<Range.Value> values = new ArrayList<>(Range.decode(ranges, content));
        for (int i = 0; i < values.size(); i++) {
            ReturnCode code = codes.get(first.get(item) + i);
            if (!code.success()) {
                values.set(i, new Range.Value(code, S7Data.empty()));
            }
        }
        return Range.encode(values);
    }
}
