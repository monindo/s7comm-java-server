package com.monindo.protocol.s7comm.server.internal;

import com.monindo.protocol.s7comm.MalformedMessageException;
import com.monindo.protocol.s7comm.ReturnCode;
import com.monindo.protocol.s7comm.S7Data;
import com.monindo.protocol.s7comm.codec.Cyclic;
import com.monindo.protocol.s7comm.codec.DataItem;
import com.monindo.protocol.s7comm.codec.Item;
import com.monindo.protocol.s7comm.codec.Pdu;
import com.monindo.protocol.s7comm.codec.Range;
import com.monindo.protocol.s7comm.codec.UserData;
import com.monindo.protocol.s7comm.diagnostics.DiagnosticEvent;
import com.monindo.protocol.s7comm.transport.EventLoop;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/** The subscriptions of one connection: the server checks the values, and sends those that changed. Loop thread only. */
final class Subscriptions {

    private static final int NO_RESOURCES = 0x8302;
    private static final int WRONG_SEQUENCE = 0x8401;
    private static final int BAD_REQUEST = 0x8500;
    private static final int LAST_ID = 0xFF;

    private final ServerContext context;
    private final EventLoop loop;
    private final String peer;
    private final Consumer<Pdu> sender;
    private final Map<Integer, Subscription> open = new HashMap<>();

    private static final class Subscription {
        Cyclic request;
        int subfunction;
        List<List<Range.Value>> last;
        EventLoop.Timer timer;
    }

    Subscriptions(ServerContext context, EventLoop loop, String peer, Consumer<Pdu> sender) {
        this.context = context;
        this.loop = loop;
        this.peer = peer;
        this.sender = sender;
    }

    /** The answer to a request of the group. */
    UserData answer(UserData request, int pduLength) {
        int limit = context.config().limits().subscriptions();
        if (limit == 0) {
            return request.refuse(CpuService.NOT_AVAILABLE);
        }
        return switch (request.subfunction()) {
            case Cyclic.CHANGES -> {
                if (open.size() >= limit) {
                    context.emit(DiagnosticEvent.Type.SECURITY_OVERLOAD, peer,
                            "too many subscriptions; see ServerLimits subscriptions");
                    yield request.refuse(NO_RESOURCES);
                }
                int id = 1;
                while (open.containsKey(id)) {
                    id++;
                }
                yield start(request, id, new Subscription(), pduLength);
            }
            case Cyclic.MODIFY -> {
                Subscription s = open.get(request.sequence());
                yield s == null ? request.refuse(WRONG_SEQUENCE) : start(request, request.sequence(), s, pduLength);
            }
            case Cyclic.END -> {
                int id = Cyclic.ended(request.data());
                Subscription s = open.remove(id);
                if (s == null) {
                    yield request.refuse(WRONG_SEQUENCE);
                }
                s.timer.cancel();
                yield request.answer(id, S7Data.empty(), false);
            }
            default -> request.refuse(CpuService.NOT_AVAILABLE);
        };
    }

    private UserData start(UserData request, int id, Subscription s, int pduLength) {
        Cyclic asked = Cyclic.decode(request.data());
        long length = UserData.ANSWER_OVERHEAD + 2;
        for (Item i : asked.items()) {
            // Before any copy: a small request can ask for a lot.
            length += DataItem.HEADER + Math.max(0, i.valueOctets()) + 1;
        }
        if (length > pduLength || id > LAST_ID) {
            return request.refuse(BAD_REQUEST);
        }
        if (s.timer != null) {
            s.timer.cancel();
        }
        s.request = asked;
        s.subfunction = request.subfunction();
        s.last = values(asked);
        open.put(id, s);
        schedule(id, s);
        return request.answer(id, message(asked, s.last), false);
    }

    private void schedule(int id, Subscription s) {
        s.timer = loop.schedule(s.request.interval(), () -> check(id, s));
    }

    private void check(int id, Subscription s) {
        schedule(id, s);
        List<List<Range.Value>> now = values(s.request);
        if (now.equals(s.last)) {
            return;
        }
        List<List<Range.Value>> changes = new ArrayList<>();
        for (int i = 0; i < now.size(); i++) {
            List<Range.Value> item = new ArrayList<>(now.get(i));
            // Only the short form has a code for a value that did not change.
            for (int r = 0; r < item.size() && !s.request.items().get(i).ranges().isEmpty(); r++) {
                if (item.get(r).equals(s.last.get(i).get(r))) {
                    item.set(r, new Range.Value(Range.UNCHANGED, S7Data.empty()));
                }
            }
            changes.add(item);
        }
        s.last = now;
        sender.accept(UserData.indication(id, s.subfunction, message(s.request, changes)).pdu(0));
    }

    /** For each item its ranges, or one value in the usual form. */
    private List<List<Range.Value>> values(Cyclic request) {
        Store store = context.config().store();
        synchronized (store) {
            return request.items().stream().map(i -> i.ranges().isEmpty() ? List.of(usual(store, i))
                    : i.ranges().stream().map(store::read).toList()).toList();
        }
    }

    private static Range.Value usual(Store store, Item i) {
        ReturnCode code = store.locate(i);
        return new Range.Value(code, code.success() ? store.read(i) : S7Data.empty());
    }

    private static S7Data message(Cyclic request, List<List<Range.Value>> values) {
        List<DataItem> items = new ArrayList<>();
        for (int i = 0; i < values.size(); i++) {
            Item item = request.items().get(i);
            Range.Value first = values.get(i).get(0);
            items.add(!item.ranges().isEmpty() ? DataItem.success(item, Range.encode(values.get(i)))
                    : first.code().success() ? DataItem.success(item, first.octets()) : DataItem.failure(first.code()));
        }
        return Cyclic.values(items);
    }

    boolean any() {
        return !open.isEmpty();
    }

    /** Ends every subscription. */
    void close() {
        open.values().forEach(s -> s.timer.cancel());
        open.clear();
    }

    /** Refuses a request that does not decode. */
    static UserData malformed(UserData request) {
        return request.refuse(BAD_REQUEST);
    }
}
