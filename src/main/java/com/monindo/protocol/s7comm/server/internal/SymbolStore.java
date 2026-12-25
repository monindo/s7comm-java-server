package com.monindo.protocol.s7comm.server.internal;

import com.monindo.protocol.s7comm.MalformedMessageException;
import com.monindo.protocol.s7comm.S7Type;
import com.monindo.protocol.s7comm.S7Value;
import com.monindo.protocol.s7comm.plus.ItemAddress;
import com.monindo.protocol.s7comm.plus.PlusTypes;
import com.monindo.protocol.s7comm.plus.PlusValue;
import com.monindo.protocol.s7comm.plus.SymbolTree;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** The values of the variables. Safe for use by many threads. */
public final class SymbolStore {

    private static final int MOST_VALUES = 1 << 20;

    /**
     * A data block.
     *
     * @param number its number
     * @param name   its name
     * @param type   the number of its type
     */
    public record Block(int number, String name, long type) {
    }

    /** One value. */
    static final class Slot {
        final String name;
        final S7Type type;
        final int length;
        /** The checksum that a request can have, or 0 if this server does not check it. */
        final long check;
        PlusValue value;

        Slot(String name, S7Type type, int length, long check) {
            this.name = name;
            this.type = type;
            this.length = length;
            this.check = check;
            this.value = PlusTypes.encode(type, length, PlusTypes.initial(type, length));
        }
    }

    private record Key(long area, List<Long> ids) {
    }

    private final List<Block> blocks;
    private final SymbolTree tree;
    private final Map<Key, Slot> slots = new HashMap<>();

    /**
     * A store with a first value in every variable.
     *
     * @param blocks the data blocks
     * @param tree   the names
     * @throws IllegalArgumentException if there are more than 1048576 values
     */
    public SymbolStore(List<Block> blocks, SymbolTree tree) {
        this.blocks = List.copyOf(blocks);
        this.tree = tree;
        tree.list(null, v -> {
            for (int i = 0; i < v.count(); i++) {
                if (slots.size() == MOST_VALUES) {
                    throw new IllegalArgumentException("more than " + MOST_VALUES + " values");
                }
                ItemAddress a = v.address(i);
                slots.put(key(a), new Slot(v.elementName(i), v.type(), v.length(), a.check()));
            }
        });
    }

    private static Key key(ItemAddress a) {
        return new Key(a.area(), a.ids());
    }

    List<Block> blocks() {
        return blocks;
    }

    SymbolTree tree() {
        return tree;
    }

    Slot slot(ItemAddress address) {
        return slots.get(key(address));
    }

    /** {@return {@code true} if the address has a checksum, and it is that of another variable} */
    static boolean wrongCheck(ItemAddress address, Slot slot) {
        return address.check() != 0 && slot.check != 0 && address.check() != slot.check;
    }

    synchronized PlusValue read(Slot slot) {
        return slot.value;
    }

    /**
     * Checks a value of a client.
     *
     * @return the value, or {@code null} if it does not go with the variable
     */
    static S7Value checked(Slot slot, PlusValue value) {
        PlusValue own = slot.value; // Its type and its shape never change.
        if (value.type() != own.type() || value.shape() != own.shape()) {
            return null;
        }
        try {
            if (slot.type.hasLength() && (value.elements().size() < 2 || value.elements().size() > own.elements().size()
                    || !value.elements().get(0).equals(own.elements().get(0)))) {
                return null;
            }
            S7Value v = PlusTypes.decode(slot.type, value);
            PlusTypes.encode(slot.type, slot.length, v);
            return v;
        } catch (MalformedMessageException | IllegalArgumentException e) {
            return null;
        }
    }

    synchronized void store(Slot slot, S7Value value) {
        slot.value = PlusTypes.encode(slot.type, slot.length, value);
    }

    private List<Slot> slots(SymbolTree.Variable v) {
        List<Slot> l = new ArrayList<>(v.count());
        for (int i = 0; i < v.count(); i++) {
            l.add(slot(v.address(i)));
        }
        return l;
    }

    /**
     * Reads a variable.
     *
     * @param name the name
     * @return the value
     * @throws IllegalArgumentException if there is no such variable
     */
    public synchronized S7Value get(String name) {
        SymbolTree.Variable v = tree.find(name);
        return S7Value.of(v.type(), slots(v).stream().map(s -> PlusTypes.decode(s.type, s.value).elements().get(0))
                .toList());
    }

    /**
     * Changes a variable.
     *
     * @param name  the name
     * @param value the value
     * @throws IllegalArgumentException if there is no such variable, or the value does not go with it
     */
    public synchronized void set(String name, S7Value value) {
        SymbolTree.Variable v = tree.find(name);
        if (value.type() != v.type() || value.count() != v.count()) {
            throw new IllegalArgumentException(name + " needs " + v.count() + " " + v.type() + ", not " + value.count() + " "
                    + value.type());
        }
        List<Slot> l = slots(v);
        List<PlusValue> values = value.elements().stream()
                .map(e -> PlusTypes.encode(v.type(), v.length(), S7Value.of(v.type(), e))).toList();
        for (int i = 0; i < l.size(); i++) {
            l.get(i).value = values.get(i);
        }
    }
}
