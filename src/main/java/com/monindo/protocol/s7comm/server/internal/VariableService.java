package com.monindo.protocol.s7comm.server.internal;

import com.monindo.protocol.s7comm.ReturnCode;
import com.monindo.protocol.s7comm.S7Address;
import com.monindo.protocol.s7comm.S7Area;
import com.monindo.protocol.s7comm.S7Data;
import com.monindo.protocol.s7comm.S7Type;
import com.monindo.protocol.s7comm.codec.DataItem;
import com.monindo.protocol.s7comm.codec.Item;
import com.monindo.protocol.s7comm.codec.Pdu;
import com.monindo.protocol.s7comm.codec.Variables;
import com.monindo.protocol.s7comm.diagnostics.DiagnosticEvent;
import com.monindo.protocol.s7comm.server.WriteEvent;
import com.monindo.protocol.s7comm.transport.EventLoop;
import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.Consumer;

/** The read and the write of variables. Loop thread only. */
final class VariableService {

    private static final int BAD_JOB = 0x8500;

    private final ServerContext context;
    private final EventLoop loop;

    VariableService(ServerContext context, EventLoop loop) {
        this.context = context;
        this.loop = loop;
    }

    private Store store() {
        return context.config().store();
    }

    Pdu read(Pdu job, int pduLength, Named named) {
        List<Item> items = Variables.items(job);
        synchronized (store()) {
            List<ReturnCode> codes = new ArrayList<>();
            for (int i = 0; i < items.size(); i++) {
                ReturnCode given = items.get(i).ranges().isEmpty() ? named.code(i) : ReturnCode.SUCCESS;
                codes.add(given.success() ? store().locate(items.get(i)) : given);
            }
            // Before any copy: a small job can ask for a lot.
            long length = Variables.READ_ANSWER;
            for (int i = 0; i < items.size(); i++) {
                int octets = codes.get(i).success() ? items.get(i).valueOctets() : 0;
                length += DataItem.HEADER + octets + (i < items.size() - 1 ? octets & 1 : 0);
            }
            if (length > pduLength) {
                return job.answer(BAD_JOB, S7Data.empty(), S7Data.empty());
            }
            List<DataItem> values = new ArrayList<>();
            for (int i = 0; i < items.size(); i++) {
                Item item = items.get(i);
                if (!codes.get(i).success()) {
                    values.add(DataItem.failure(codes.get(i)));
                } else {
                    S7Data d = store().read(item);
                    values.add(DataItem.success(item, item.ranges().isEmpty() ? d : named.ranges(i, item.ranges(), d)));
                }
            }
            return Variables.readAnswer(job, values);
        }
    }

    /** One write job while the application decides. Loop thread only. */
    private final class Writing {
        final Pdu job;
        final InetSocketAddress client;
        final List<Item> items;
        final List<DataItem> values;
        final ReturnCode[] codes;
        final Consumer<Pdu> answer;
        EventLoop.Timer timer;
        int open;

        Writing(Pdu job, InetSocketAddress client, Consumer<Pdu> answer) {
            this.job = job;
            this.client = client;
            this.items = Variables.items(job);
            this.values = Variables.values(job, items.size());
            this.codes = new ReturnCode[items.size()];
            this.answer = answer;
        }

        WriteEvent event(int i) {
            return new WriteEvent(client, address(items.get(i)), values.get(i).data());
        }

        void decided(int i, ReturnCode code) {
            if (codes[i] == null) {
                codes[i] = code.success() ? store(i) : code;
                if (--open == 0) {
                    finish();
                }
            }
        }

        ReturnCode store(int i) {
            ReturnCode done = context.config().store().store(items.get(i), values.get(i).data());
            if (done.success()) {
                WriteEvent e = event(i);
                context.tell(() -> context.config().onWrite().accept(e));
            }
            return done;
        }

        void finish() {
            if (timer != null) {
                timer.cancel();
            }
            answer.accept(Variables.writeAnswer(job, List.of(codes)));
        }
    }

    /**
     * Does a write job, or asks the application first.
     *
     * @param named  what a request handler decided
     * @param answer gets the answer, now or later, on the loop thread
     */
    void write(Pdu job, InetSocketAddress client, Named named, Consumer<Pdu> answer) {
        Writing w = new Writing(job, client, answer);
        List<Integer> asked = new ArrayList<>();
        synchronized (store()) {
            for (int i = 0; i < w.items.size(); i++) {
                ReturnCode given = w.items.get(i).ranges().isEmpty() ? named.code(i) : ReturnCode.SUCCESS;
                ReturnCode code = given.success() ? check(w.items.get(i), w.values.get(i).data(), client) : given;
                if (code.success() && context.config().handler() != null) {
                    asked.add(i);
                } else {
                    w.codes[i] = code.success() ? w.store(i) : code;
                }
            }
        }
        w.open = asked.size();
        if (asked.isEmpty()) {
            w.finish();
            return;
        }
        w.timer = loop.schedule(context.config().handlerTimeout(), () -> {
            context.emit(DiagnosticEvent.Type.HANDLER_ERROR, client.toString(),
                    "no decision in time; see S7Server.Builder writeHandler");
            asked.forEach(i -> w.decided(i, ReturnCode.HARDWARE_FAULT));
        });
        asked.forEach(i -> ask(w, i));
    }

    private void ask(Writing w, int i) {
        WriteEvent event = w.event(i);
        context.call(() -> {
            CompletionStage<ReturnCode> decision;
            try {
                decision = context.config().handler().apply(event);
            } catch (RuntimeException e) {
                decide(w, i, null, e);
                return;
            }
            decision.whenComplete((code, failure) -> decide(w, i, code, failure));
        });
    }

    private void decide(Writing w, int i, ReturnCode code, Throwable failure) {
        if (failure != null) {
            context.emit(DiagnosticEvent.Type.HANDLER_ERROR, w.client.toString(), "write handler failed: " + failure);
        }
        try {
            loop.execute(() -> w.decided(i, failure == null && code != null ? code : ReturnCode.HARDWARE_FAULT));
        } catch (RejectedExecutionException e) {
            context.diagnostics().count(DiagnosticEvent.Type.HANDLER_ERROR); // The server is closed.
        }
    }

    private ReturnCode check(Item i, S7Data data, InetSocketAddress client) {
        // The short form only reads.
        ReturnCode found = i.ranges().isEmpty() ? store().locate(i) : ReturnCode.INVALID_ADDRESS;
        if (!found.success()) {
            return found;
        }
        S7Address a = address(i);
        if (!context.config().policy().allowsWrite(a.area(), a.dataBlock())) {
            context.emit(DiagnosticEvent.Type.SECURITY_REFUSED, client.toString(), "write of " + a + " refused; see "
                    + (a.area() == S7Area.DATA_BLOCK ? "AccessPolicy allowDataBlock" : "AccessPolicy allowArea"));
            return ReturnCode.ACCESS_DENIED;
        }
        return data.length() == i.valueOctets() ? ReturnCode.SUCCESS : ReturnCode.TYPE_INCONSISTENT;
    }

    /** The address of an item that the store has. */
    static S7Address address(Item i) {
        for (S7Area area : S7Area.values()) {
            if (area.code() == (i.area() == 0x85 ? 0x84 : i.area())) {
                int db = area == S7Area.DATA_BLOCK ? i.db() : 0;
                if (area.numbered()) {
                    return new S7Address(area, 0, i.address(), 0, area == S7Area.TIMERS ? S7Type.TIMER : S7Type.COUNTER,
                            0, i.count());
                }
                return i.size() == Item.BIT ? new S7Address(area, db, i.address() / 8, i.address() % 8, S7Type.BOOL, 0, 1)
                        : S7Address.octets(area, db, i.address() / 8, i.valueOctets());
            }
        }
        throw new IllegalStateException("the store has no such area");
    }
}
