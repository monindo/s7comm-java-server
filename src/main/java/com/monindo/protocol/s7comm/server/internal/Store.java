package com.monindo.protocol.s7comm.server.internal;

import com.monindo.protocol.s7comm.ReturnCode;
import com.monindo.protocol.s7comm.S7Area;
import com.monindo.protocol.s7comm.S7Data;
import com.monindo.protocol.s7comm.codec.Item;
import com.monindo.protocol.s7comm.codec.Range;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/** The octets of every area. All access holds the lock of the store, so that a job sees one state. */
public final class Store {

    private static final int DATA_BLOCK = S7Area.DATA_BLOCK.code();
    private static final int INSTANCE_DATA_BLOCK = 0x85;

    /** Area code and data block number to octets. */
    private final Map<Integer, byte[]> areas = new TreeMap<>();
    private boolean frozen;

    /** An empty store. */
    public Store() {
        // Areas come with add.
    }

    private static int key(int area, int db) {
        return area == DATA_BLOCK || area == INSTANCE_DATA_BLOCK ? DATA_BLOCK << 16 | db : area << 16;
    }

    /**
     * Adds an area.
     *
     * @param area   the area code
     * @param db     the data block, or 0
     * @param octets the size
     */
    public synchronized void define(int area, int db, int octets) {
        if (frozen) {
            throw new IllegalStateException("the memory is built");
        }
        areas.put(key(area, db), new byte[octets]);
    }

    /** Ends the changes of the areas. */
    public synchronized void freeze() {
        frozen = true;
    }

    /** {@return the numbers of the data blocks, in order} */
    public synchronized List<Integer> dataBlocks() {
        return areas.keySet().stream().filter(k -> k >>> 16 == DATA_BLOCK).map(k -> k & 0xFFFF).toList();
    }

    /**
     * The size of a data block.
     *
     * @param db the number
     * @return the size in octets, or -1 if it does not exist
     */
    public synchronized int size(int db) {
        byte[] m = areas.get(key(DATA_BLOCK, db));
        return m == null ? -1 : m.length;
    }

    private static boolean numbered(int area) {
        return area == S7Area.TIMERS.code() || area == S7Area.COUNTERS.code();
    }

    private static int offset(Item i) {
        return numbered(i.area()) ? i.address() * 2 : i.address() / 8;
    }

    /**
     * Tells whether an item names octets of the store.
     *
     * @param i the item
     * @return success, or why not
     */
    public synchronized ReturnCode locate(Item i) {
        if (!i.ranges().isEmpty()) {
            return ReturnCode.SUCCESS; // Each range has its own code.
        }
        if (i.size() == 0) {
            return ReturnCode.INVALID_ADDRESS; // An unknown address form.
        }
        int octets = i.valueOctets();
        if (octets < 0) {
            return ReturnCode.TYPE_NOT_SUPPORTED;
        }
        if (numbered(i.area()) != numbered(i.size())) {
            return ReturnCode.TYPE_INCONSISTENT;
        }
        byte[] m = areas.get(key(i.area(), i.db()));
        if (m == null) {
            return key(i.area(), i.db()) >>> 16 == DATA_BLOCK ? ReturnCode.NOT_FOUND : ReturnCode.INVALID_ADDRESS;
        }
        boolean bit = i.size() == Item.BIT;
        boolean aligned = bit ? i.count() == 1 : numbered(i.area()) || i.address() % 8 == 0;
        return octets > 0 && aligned && offset(i) + octets <= m.length ? ReturnCode.SUCCESS : ReturnCode.INVALID_ADDRESS;
    }

    /**
     * Reads the octets of an item that {@link #locate} accepts.
     *
     * @param i the item
     * @return the octets; 0 or 1 for a bit
     */
    public synchronized S7Data read(Item i) {
        if (!i.ranges().isEmpty()) {
            return Range.encode(i.ranges().stream().map(this::read).toList());
        }
        byte[] m = areas.get(key(i.area(), i.db()));
        int from = offset(i);
        if (i.size() == Item.BIT) {
            return S7Data.of(new byte[] {(byte) (m[from] >> i.address() % 8 & 1)});
        }
        return S7Data.of(Arrays.copyOfRange(m, from, from + i.valueOctets()));
    }

    /**
     * Reads a range of a data block.
     *
     * @param r the range
     * @return the octets, or why there are none
     */
    public synchronized Range.Value read(Range r) {
        byte[] m = areas.get(key(DATA_BLOCK, r.db()));
        if (m == null || r.octets() == 0 || r.start() + r.octets() > m.length) {
            return new Range.Value(m == null ? ReturnCode.NOT_FOUND : ReturnCode.INVALID_ADDRESS, S7Data.empty());
        }
        return new Range.Value(ReturnCode.SUCCESS, S7Data.of(Arrays.copyOfRange(m, r.start(), r.start() + r.octets())));
    }

    /**
     * Writes the octets of an item.
     *
     * @param i the item
     * @param d the octets
     * @return success, or why nothing changed
     */
    public synchronized ReturnCode store(Item i, S7Data d) {
        ReturnCode found = locate(i);
        if (!found.success()) {
            return found;
        }
        if (d.length() != i.valueOctets()) {
            return ReturnCode.TYPE_INCONSISTENT;
        }
        byte[] m = areas.get(key(i.area(), i.db()));
        int at = offset(i);
        if (i.size() == Item.BIT) {
            int mask = 1 << i.address() % 8;
            m[at] = (byte) ((d.unsigned(0, 1) & 1) != 0 ? m[at] | mask : m[at] & ~mask);
        } else {
            System.arraycopy(d.bytes(), 0, m, at, d.length());
        }
        return ReturnCode.SUCCESS;
    }
}
