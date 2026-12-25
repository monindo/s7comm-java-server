package com.monindo.protocol.s7comm.server;

import com.monindo.protocol.s7comm.ReturnCode;
import com.monindo.protocol.s7comm.S7Address;
import com.monindo.protocol.s7comm.S7Area;
import com.monindo.protocol.s7comm.S7Data;
import com.monindo.protocol.s7comm.S7Value;
import com.monindo.protocol.s7comm.codec.Item;
import com.monindo.protocol.s7comm.codec.Values;
import com.monindo.protocol.s7comm.server.internal.Store;

/**
 * The data that a server shows: data blocks, markers, inputs, outputs, timers and counters. Every octet is 0 at the start.
 * {@snippet class=JavadocSnippetsTest region=memory}
 *
 * <p>The memory is safe for use by many threads. The application can change it at any time, also while the server runs.
 * One call of {@link #set(S7Address, S7Value)} and one job of a client are each done as a whole: a client never reads one
 * half of a value.
 */
public final class S7Memory {

    private final Store store;

    private S7Memory(Store store) {
        this.store = store;
    }

    /**
     * Starts a memory.
     *
     * @return the builder; it has no area yet
     */
    public static Builder builder() {
        return new Builder();
    }

    /** Collects the areas and their sizes. */
    public static final class Builder {

        private static final int MAX_SIZE = 0x10000;
        private final Store store = new Store();

        private Builder() {
        }

        private Builder add(S7Area area, int number, int octets) {
            if (octets < 1 || octets > MAX_SIZE) {
                throw new IllegalArgumentException("the size must be 1 to 65536");
            }
            store.define(area.code(), number, octets);
            return this;
        }

        /**
         * Adds a data block. A second call with the same number replaces the first one.
         *
         * @param number the number, 1 to 65535
         * @param octets the size, 1 to 65536 octets
         * @return this builder
         * @throws IllegalArgumentException if a value is out of its range
         */
        public Builder dataBlock(int number, int octets) {
            if (number < 1 || number > 0xFFFF) {
                throw new IllegalArgumentException("the data block number must be 1 to 65535");
            }
            return add(S7Area.DATA_BLOCK, number, octets);
        }

        /**
         * Adds the inputs, the outputs, the markers or the periphery.
         *
         * @param area   the area
         * @param octets the size, 1 to 65536 octets
         * @return this builder
         * @throws IllegalArgumentException if the size is out of its range, or the area is another one
         */
        public Builder area(S7Area area, int octets) {
            if (area == S7Area.DATA_BLOCK || area.numbered()) {
                throw new IllegalArgumentException("use dataBlock, timers or counters");
            }
            return add(area, 0, octets);
        }

        /**
         * Adds timers.
         *
         * @param count the number of timers, 1 to 32768
         * @return this builder
         * @throws IllegalArgumentException if the number is out of its range
         */
        public Builder timers(int count) {
            return add(S7Area.TIMERS, 0, Math.multiplyExact(count, 2));
        }

        /**
         * Adds counters.
         *
         * @param count the number of counters, 1 to 32768
         * @return this builder
         * @throws IllegalArgumentException if the number is out of its range
         */
        public Builder counters(int count) {
            return add(S7Area.COUNTERS, 0, Math.multiplyExact(count, 2));
        }

        /**
         * Creates the memory. The builder cannot be used again.
         *
         * @return the memory
         */
        public S7Memory build() {
            store.freeze();
            return new S7Memory(store);
        }
    }

    Store store() {
        return store;
    }

    private static Item item(S7Address address) {
        return Item.of(address);
    }

    private void check(S7Address address) {
        if (!store.locate(item(address)).success()) {
            throw new IllegalArgumentException("the memory does not have " + address);
        }
    }

    /**
     * Reads a value.
     *
     * @param address the address
     * @return the value
     * @throws IllegalArgumentException if the memory does not have the address
     * @throws com.monindo.protocol.s7comm.MalformedMessageException if the octets are not a value of the type, for example
     *                                                              after a wrong write of a client
     */
    public S7Value get(S7Address address) {
        check(address);
        S7Data d = store.read(item(address));
        return item(address).size() == Item.BIT ? Values.bit(d) : Values.decode(address, d);
    }

    /**
     * Reads a value.
     *
     * @param address the address, as {@link S7Address#parse(String)} reads it
     * @return the value
     * @throws IllegalArgumentException if the text is not an address, or the memory does not have it
     * @throws com.monindo.protocol.s7comm.MalformedMessageException if the octets are not a value of the type
     */
    public S7Value get(String address) {
        return get(S7Address.parse(address));
    }

    /**
     * Changes a value. No policy and no listener applies: they are for the clients.
     *
     * @param address the address
     * @param value   the value; its type and its number of elements must be those of the address
     * @throws IllegalArgumentException if the memory does not have the address, or the value does not go with it
     */
    public void set(S7Address address, S7Value value) {
        S7Data d = Values.encode(address, value);
        check(address);
        ReturnCode done = store.store(item(address), d);
        if (!done.success()) {
            throw new IllegalArgumentException("the memory does not have " + address);
        }
    }

    /**
     * Changes a value.
     *
     * @param address the address, as {@link S7Address#parse(String)} reads it
     * @param value   the value; its type and its number of elements must be those of the address
     * @throws IllegalArgumentException if the text is not an address, the memory does not have it, or the value does not
     *                                  go with it
     */
    public void set(String address, S7Value value) {
        set(S7Address.parse(address), value);
    }
}
