package com.monindo.protocol.s7comm.server.internal;

import com.monindo.protocol.s7comm.BlockEntry;
import com.monindo.protocol.s7comm.BlockInfo;
import com.monindo.protocol.s7comm.BlockType;
import com.monindo.protocol.s7comm.CpuState;
import com.monindo.protocol.s7comm.MalformedMessageException;
import com.monindo.protocol.s7comm.S7Data;
import com.monindo.protocol.s7comm.SystemStatusList;
import com.monindo.protocol.s7comm.codec.Bcd;
import com.monindo.protocol.s7comm.codec.Blocks;
import com.monindo.protocol.s7comm.codec.Control;
import com.monindo.protocol.s7comm.codec.Pdu;
import com.monindo.protocol.s7comm.codec.StatusLists;
import com.monindo.protocol.s7comm.codec.UserData;
import com.monindo.protocol.s7comm.codec.Writer;
import com.monindo.protocol.s7comm.diagnostics.DiagnosticEvent;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import java.util.stream.Stream;

/** The services besides the variables, for one connection. Loop thread only. */
final class CpuService {

    static final int NOT_AVAILABLE = 0x8104;
    private static final int ACCESS_REFUSED = 0x8703;
    private static final int PROTECTED = 0xD241;
    private static final int UNKNOWN_LIST = 0xD401;
    private static final int UNKNOWN_INDEX = 0xD402;
    private static final int WRONG_SEQUENCE = 0x8401;
    private static final int WRONG_TIME = 0xDC01;
    private static final int BAD_REQUEST = 0x8500;
    private static final int LANGUAGE_DB = 5;
    private static final int LIMIT_RECORD = 36;
    /** Answers in several parts that one client can have open. */
    private static final int OPEN_ANSWERS = 8;

    private final ServerContext context;
    private final String peer;
    private final Consumer<MalformedMessageException> malformed;
    /** The rest of an answer, by sequence number. */
    private final Map<Integer, Rest> open = new LinkedHashMap<>();
    private int sequence;

    private record Rest(int group, int subfunction, S7Data data) {
    }

    CpuService(ServerContext context, String peer, Consumer<MalformedMessageException> malformed) {
        this.malformed = malformed;
        this.context = context;
        this.peer = peer;
    }

    private void refused(String what, String setting) {
        context.emit(DiagnosticEvent.Type.SECURITY_REFUSED, peer, what + " refused; see AccessPolicy " + setting);
    }

    Pdu control(Pdu job) {
        Control.Action action = Control.action(job);
        if (action == Control.Action.OTHER) {
            return job.answer(NOT_AVAILABLE, S7Data.empty(), S7Data.empty());
        }
        if (!context.config().policy().allowsControl()) {
            refused(action.toString(), "allowControl");
            return job.answer(ACCESS_REFUSED, S7Data.empty(), S7Data.empty());
        }
        CpuState state = action == Control.Action.STOP ? CpuState.STOP : CpuState.RUN;
        context.state(state);
        context.tell(() -> context.config().onState().accept(state));
        return job.answer(0, job.parameters().slice(0, 1), S7Data.empty());
    }

    UserData answer(UserData request, int pduLength) {
        int room = pduLength - UserData.ANSWER_OVERHEAD;
        if (request.sequence() != 0) {
            Rest rest = open.remove(request.sequence());
            if (rest == null || rest.group() != request.group() || rest.subfunction() != request.subfunction()) {
                return request.refuse(WRONG_SEQUENCE);
            }
            return part(request, request.sequence(), rest.data(), room);
        }
        Object answer;
        try {
            answer = first(request);
        } catch (MalformedMessageException e) {
            malformed.accept(e);
            answer = BAD_REQUEST;
        }
        if (answer instanceof Integer error) {
            return request.refuse(error);
        }
        sequence = sequence % 0xFF + 1;
        return part(request, sequence, (S7Data) answer, room);
    }

    private UserData part(UserData request, int number, S7Data data, int room) {
        if (data.length() <= room) {
            return request.answer(number, data, false);
        }
        if (open.size() >= OPEN_ANSWERS) {
            open.remove(open.keySet().iterator().next());
        }
        // An even part keeps the entries of a list whole on every client that does not join the parts.
        int length = room & ~3;
        open.put(number, new Rest(request.group(), request.subfunction(), data.slice(length, data.length() - length)));
        return request.answer(number, data.slice(0, length), true);
    }

    /** The data of the answer, or an error word. */
    private Object first(UserData u) {
        return switch (u.group() << 8 | u.subfunction()) {
            case UserData.CPU << 8 | 1 -> statusList(u.data());
            case UserData.CLOCK << 8 | 1 -> Bcd.clock(context.now());
            case UserData.CLOCK << 8 | 2 -> setClock(u.data());
            case UserData.BLOCKS << 8 | Blocks.COUNT ->
                    Blocks.counts(Map.of(BlockType.DB, context.config().store().dataBlocks().size()));
            case UserData.BLOCKS << 8 | Blocks.LIST -> list(Blocks.listRequest(u.data()));
            case UserData.BLOCKS << 8 | Blocks.INFO -> info(Blocks.infoRequest(u.data()));
            default -> NOT_AVAILABLE;
        };
    }

    private Object setClock(S7Data data) {
        if (!context.config().policy().allowsClock()) {
            refused("clock setting", "allowClock");
            return PROTECTED;
        }
        LocalDateTime time;
        try {
            time = Bcd.clock(data);
        } catch (MalformedMessageException e) {
            return WRONG_TIME;
        }
        context.setClock(time);
        return S7Data.empty();
    }

    private static BlockEntry entry(int db) {
        return new BlockEntry(BlockType.DB, db, 1, LANGUAGE_DB);
    }

    private Object list(BlockType type) {
        List<Integer> blocks = type == BlockType.DB ? context.config().store().dataBlocks() : List.of();
        return blocks.isEmpty() ? Blocks.NOT_FOUND : Blocks.list(blocks.stream().map(CpuService::entry).toList());
    }

    private Object info(BlockEntry asked) {
        int size = asked.type() == BlockType.DB ? context.config().store().size(asked.number()) : -1;
        if (size < 0) {
            return Blocks.NOT_FOUND;
        }
        return Blocks.info(new BlockInfo(entry(asked.number()), size, Math.min(size, 0xFFFF), 0, false, context.started(),
                context.started(), "", "", "", "1.0", 0));
    }

    private Object statusList(S7Data request) {
        if (request.length() != 4) {
            throw new MalformedMessageException("status list request of a wrong length");
        }
        int id = (int) request.unsigned(0, 2);
        int index = (int) request.unsigned(2, 2);
        List<SystemStatusList> known = lists().stream().filter(l -> l.id() == id).toList();
        for (SystemStatusList l : known) {
            if (l.index() == index) {
                return StatusLists.encode(l);
            }
        }
        return known.isEmpty() ? UNKNOWN_LIST : UNKNOWN_INDEX;
    }

    private List<SystemStatusList> lists() {
        // A list of the application replaces the one of the server.
        List<SystemStatusList> all = new ArrayList<>(context.config().lists());
        all.add(StatusLists.module(context.config().identity()));
        all.add(StatusLists.component(context.config().identity()));
        all.add(new SystemStatusList(StatusLists.COMMUNICATION, 1, List.of(new Writer().u16(1)
                .u16(context.config().limits().pduLength()).u16(context.config().limits().connections())
                .zeros(LIMIT_RECORD - 2).data())));
        all.add(StatusLists.state(context.state()));
        S7Data open1 = new Writer().u16(4).u16(1).u16(0).u16(1).u16(1).zeros(30).data();
        all.add(new SystemStatusList(StatusLists.PROTECTION, 4, List.of(open1)));
        all.add(new SystemStatusList(StatusLists.PROTECTION_OLD, 4, List.of(open1)));
        all.add(new SystemStatusList(0, 0, Stream.concat(Stream.of(0), all.stream().map(SystemStatusList::id))
                .distinct().sorted().map(id -> new Writer().u16(id).data()).toList()));
        return all;
    }
}
