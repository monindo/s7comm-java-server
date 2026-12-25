package com.monindo.protocol.s7comm.server;

import com.monindo.protocol.s7comm.S7Area;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.Objects;
import java.util.Set;

/**
 * What clients may change. S7comm does not authenticate clients, so everything is refused until the application allows
 * it. Clients can always read. Give the policy to {@link S7Server.Builder#policy(AccessPolicy)}.
 * {@snippet class=JavadocSnippetsTest region=policy}
 *
 * <p>A refused write gets the return code 0x03, or "access denied" in S7comm-plus. Each refusal gives a
 * {@link com.monindo.protocol.s7comm.diagnostics.DiagnosticEvent.Type#SECURITY_REFUSED SECURITY_REFUSED} event, which
 * names the builder method that allows the request. A policy cannot change: build a new server to change it.
 */
public final class AccessPolicy {

    private final Set<S7Area> areas;
    private final Set<Integer> dataBlocks;
    private final boolean clock;
    private final boolean control;

    private AccessPolicy(Builder b) {
        this.areas = Set.copyOf(b.areas);
        this.dataBlocks = Set.copyOf(b.dataBlocks);
        this.clock = b.clock;
        this.control = b.control;
    }

    /**
     * Returns the policy that refuses every change. This is the default of the server.
     *
     * @return the default policy
     */
    public static AccessPolicy readOnly() {
        return new Builder().build();
    }

    /**
     * Starts a policy.
     *
     * @return the builder; it allows nothing yet
     */
    public static Builder builder() {
        return new Builder();
    }

    /**
     * Tells whether clients may write in an area.
     *
     * @param area      the area
     * @param dataBlock the number of the data block, or 0 in another area
     * @return {@code true} when allowed
     */
    public boolean allowsWrite(S7Area area, int dataBlock) {
        return areas.contains(area) || area == S7Area.DATA_BLOCK && dataBlocks.contains(dataBlock);
    }

    /**
     * Tells whether clients may set the clock.
     *
     * @return {@code true} when allowed
     */
    public boolean allowsClock() {
        return clock;
    }

    /**
     * Tells whether clients may stop and start the CPU.
     *
     * @return {@code true} when allowed
     */
    public boolean allowsControl() {
        return control;
    }

    /** Collects what is allowed. */
    public static final class Builder {

        private final Set<S7Area> areas = EnumSet.noneOf(S7Area.class);
        private final Set<Integer> dataBlocks = new HashSet<>();
        private boolean clock;
        private boolean control;

        private Builder() {
        }

        /**
         * Allows writes in one data block.
         *
         * @param number the number of the data block, 1 to 65535
         * @return this builder
         * @throws IllegalArgumentException if the number is out of its range
         */
        public Builder allowDataBlock(int number) {
            if (number < 1 || number > 0xFFFF) {
                throw new IllegalArgumentException("the data block number must be 1 to 65535");
            }
            dataBlocks.add(number);
            return this;
        }

        /**
         * Allows writes in a whole area. {@link S7Area#DATA_BLOCK} allows every data block: prefer
         * {@link #allowDataBlock(int)}.
         *
         * @param area the area
         * @return this builder
         */
        public Builder allowArea(S7Area area) {
            areas.add(Objects.requireNonNull(area, "area"));
            return this;
        }

        /**
         * Allows clients to set the clock of the server. The clock of the host does not change.
         *
         * @return this builder
         */
        public Builder allowClock() {
            this.clock = true;
            return this;
        }

        /**
         * Allows clients to stop and start the CPU that the server shows. The server changes the state that it reports
         * and calls {@link S7Server.Builder#onStateChange}. It does not stop.
         *
         * @return this builder
         */
        public Builder allowControl() {
            this.control = true;
            return this;
        }

        /**
         * Creates the policy.
         *
         * @return the policy
         */
        public AccessPolicy build() {
            return new AccessPolicy(this);
        }
    }
}
