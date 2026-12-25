package com.monindo.protocol.s7comm.server.plus;

import com.monindo.protocol.s7comm.S7Area;
import com.monindo.protocol.s7comm.S7Type;
import com.monindo.protocol.s7comm.S7Value;
import com.monindo.protocol.s7comm.plus.Ids;
import com.monindo.protocol.s7comm.plus.PlusTypes;
import com.monindo.protocol.s7comm.plus.SymbolChecksum;
import com.monindo.protocol.s7comm.plus.SymbolTree;
import com.monindo.protocol.s7comm.plus.TypeMember;
import com.monindo.protocol.s7comm.server.internal.SymbolStore;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

/**
 * The variables that an {@link S7PlusServer} shows: data blocks and tags, by name. They have no addresses, as in a data
 * block with optimized access.
 * {@snippet class=PlusSnippetsTest region=memory}
 *
 * <p>The memory is safe for use by many threads. The application can change it at any time, also while the server runs.
 */
public final class SymbolMemory {

    private final SymbolStore store;

    private SymbolMemory(SymbolStore store) {
        this.store = store;
    }

    SymbolStore store() {
        return store;
    }

    /**
     * Starts a memory.
     *
     * @return the builder; it has no variable yet
     */
    public static Builder builder() {
        return new Builder();
    }

    /**
     * Reads a variable: one value, or all the values of an array.
     *
     * @param name the name, for example {@code Tank.level}
     * @return the value
     * @throws IllegalArgumentException if there is no such variable
     */
    public S7Value get(String name) {
        return store.get(name);
    }

    /**
     * Changes a variable. No policy and no listener applies: they are for the clients.
     *
     * @param name  the name
     * @param value the value; an array needs all its values
     * @throws IllegalArgumentException if there is no such variable, or the value does not go with it
     */
    public void set(String name, S7Value value) {
        store.set(name, value);
    }

    /** Collects the data blocks and the tags. */
    public static final class Builder {

        private static final long TYPE_OF_BLOCK = 0x9200_0000L;
        private static final long FIRST_STRUCTURE = 0x9100_0001L;
        private final List<SymbolStore.Block> blocks = new ArrayList<>();
        private final Map<Long, List<TypeMember>> types = new HashMap<>();
        private final List<SymbolTree.Root> roots = new ArrayList<>();
        private long nextStructure = FIRST_STRUCTURE;
        private boolean checksums = true;

        private Builder() {
        }

        /**
         * Adds a data block.
         *
         * @param number    the number, 1 to 65535
         * @param name      the name
         * @param variables receives the members of the block, and adds the variables
         * @return this builder
         * @throws IllegalArgumentException if the number is out of its range, or the number or the name is used
         */
        public Builder dataBlock(int number, String name, Consumer<Members> variables) {
            if (number < 1 || number > 0xFFFF) {
                throw new IllegalArgumentException("the data block number must be 1 to 65535");
            }
            Members.check(name);
            if (blocks.stream().anyMatch(b -> b.number() == number || b.name().equals(name))) {
                throw new IllegalArgumentException("there is already a data block " + number + " or " + name);
            }
            long type = TYPE_OF_BLOCK + number;
            Members m = new Members(this);
            variables.accept(m);
            types.put(type, List.copyOf(m.members));
            blocks.add(new SymbolStore.Block(number, name, type));
            roots.add(new SymbolTree.Root(name, Ids.DATA_BLOCK + number, type));
            return this;
        }

        /**
         * Adds the tags of the inputs, the outputs or the markers. A second call for the same area replaces the first one.
         *
         * @param area the area
         * @param tags receives the members of the area, and adds the tags
         * @return this builder
         * @throws IllegalArgumentException if the area is another one
         */
        public Builder tags(S7Area area, Consumer<Members> tags) {
            long object = switch (area) {
                case INPUTS -> Ids.INPUTS;
                case OUTPUTS -> Ids.OUTPUTS;
                case MARKERS -> Ids.MARKERS;
                default -> throw new IllegalArgumentException("tags are in the inputs, the outputs or the markers");
            };
            long type = Ids.TYPE_INPUTS + (object - Ids.INPUTS) * (Ids.TYPE_OUTPUTS - Ids.TYPE_INPUTS);
            Members m = new Members(this);
            tags.accept(m);
            types.put(type, List.copyOf(m.members));
            roots.removeIf(r -> r.area() == object);
            roots.add(new SymbolTree.Root("", object, type));
            return this;
        }

        /**
         * Gives no checksums to the clients, for a test of a client with such a CPU. A client then has no way to see that an
         * address belongs to an earlier program.
         *
         * @return this builder
         */
        public Builder withoutChecksums() {
            checksums = false;
            return this;
        }

        private static TypeMember checked(TypeMember m) {
            return new TypeMember(m.name(), m.id(), SymbolChecksum.member(m.name(), m.dataType(), m.dimensions()),
                    m.dataType(), m.flags(), m.bits(), m.length(), m.optimized(), m.standard(), m.dimensions(), m.count(),
                    m.type());
        }

        /**
         * Creates the memory. Numbers are 0, texts are empty.
         *
         * @return the memory
         * @throws IllegalArgumentException if there are more than 1048576 values
         */
        public SymbolMemory build() {
            Map<Long, List<TypeMember>> all = new HashMap<>(types);
            if (checksums) {
                all.replaceAll((type, members) -> members.stream().map(Builder::checked).toList());
            }
            return new SymbolMemory(new SymbolStore(blocks, new SymbolTree(roots, all)));
        }
    }

    /** The variables of a data block, of an area or of a structure. */
    public static final class Members {

        private static final int LONGEST_NAME = 128;
        private static final int LONGEST_STRING = 254;
        private static final int LONGEST_WSTRING = 16_382;
        private static final int MOST_DIMENSIONS = 6;
        private static final long MOST_ELEMENTS = 1 << 20;
        /** The first member of a block has this id in a CPU. */
        private static final int FIRST_ID = 9;
        private static final int FLAGS = 0x0AC0;
        private final Builder owner;
        private final List<TypeMember> members = new ArrayList<>();
        private final Set<String> names = new HashSet<>();
        private long offset;

        private Members(Builder owner) {
            this.owner = owner;
        }

        private static void check(String name) {
            if (name.isEmpty() || name.getBytes(StandardCharsets.UTF_8).length > LONGEST_NAME) {
                throw new IllegalArgumentException("a name has 1 to " + LONGEST_NAME + " octets");
            }
        }

        private static List<TypeMember.Dimension> dimensions(int... bounds) {
            if (bounds.length == 0 || bounds.length % 2 != 0 || bounds.length > 2 * MOST_DIMENSIONS) {
                throw new IllegalArgumentException("give the first and the last index of 1 to 6 dimensions");
            }
            List<TypeMember.Dimension> l = new ArrayList<>();
            long count = 1;
            for (int i = 0; i < bounds.length; i += 2) {
                long n = (long) bounds[i + 1] - bounds[i] + 1;
                if (n < 1 || (count *= n) > MOST_ELEMENTS) {
                    throw new IllegalArgumentException("wrong bounds of an array");
                }
                l.add(0, new TypeMember.Dimension(bounds[i], n)); // The last index comes first in the protocol.
            }
            return l;
        }

        private Members add(String name, int dataType, int form, int length, long octets,
                List<TypeMember.Dimension> dimensions, long type) {
            check(name);
            if (!names.add(name)) {
                throw new IllegalArgumentException("there are two variables named " + name);
            }
            long count = dimensions.stream().mapToLong(TypeMember.Dimension::count).reduce(1, (a, b) -> a * b);
            members.add(new TypeMember(name, FIRST_ID + members.size(), 0, dataType, form << 12 | FLAGS, 0, length, offset,
                    offset, dimensions, dimensions.isEmpty() ? 0 : count, type));
            offset += (octets * count + 1) / 2 * 2;
            return this;
        }

        private static void length(S7Type type, int length) {
            int most = type == S7Type.STRING ? LONGEST_STRING : type == S7Type.WSTRING ? LONGEST_WSTRING : 0;
            if (most == 0 ? length != 0 : length < 1 || length > most) {
                throw new IllegalArgumentException(most == 0 ? "a " + type + " has no length"
                        : "a " + type + " needs a length of 1 to " + most);
            }
        }

        /**
         * Adds a variable.
         *
         * @param name the name
         * @param type the data type, not a text and not {@link S7Type#DTL}, a timer or a counter
         * @return these members
         * @throws IllegalArgumentException if the name is used, or the type is not possible
         */
        public Members variable(String name, S7Type type) {
            length(type, 0);
            return add(name, PlusTypes.code(type), 8, 0, PlusTypes.octets(type, 0), List.of(), 0);
        }

        /**
         * Adds a text.
         *
         * @param name   the name
         * @param type   {@link S7Type#STRING} or {@link S7Type#WSTRING}
         * @param length the most characters, 1 to 254, or to 16382 in a {@code WSTRING}
         * @return these members
         * @throws IllegalArgumentException if the name is used, or the length is not possible
         */
        public Members text(String name, S7Type type, int length) {
            length(type, length);
            return add(name, PlusTypes.code(type), 9, length, PlusTypes.octets(type, length), List.of(), 0);
        }

        /**
         * Adds an array.
         *
         * @param name   the name
         * @param type   the data type of the elements, as in {@link #variable}
         * @param bounds the first and the last index of each dimension, for example {@code 0, 9} or {@code 1, 3, 1, 4}
         * @return these members
         * @throws IllegalArgumentException if the name is used, or the bounds or the type are not possible
         */
        public Members array(String name, S7Type type, int... bounds) {
            length(type, 0);
            List<TypeMember.Dimension> d = dimensions(bounds);
            return add(name, PlusTypes.code(type), d.size() == 1 ? 10 : 11, 0, PlusTypes.octets(type, 0), d, 0);
        }

        /**
         * Adds an array of texts.
         *
         * @param name   the name
         * @param type   {@link S7Type#STRING} or {@link S7Type#WSTRING}
         * @param length the most characters of each text
         * @param bounds the first and the last index of each dimension
         * @return these members
         * @throws IllegalArgumentException if the name is used, or the bounds or the length are not possible
         */
        public Members texts(String name, S7Type type, int length, int... bounds) {
            length(type, length);
            List<TypeMember.Dimension> d = dimensions(bounds);
            return add(name, PlusTypes.code(type), d.size() == 1 ? 10 : 11, length, PlusTypes.octets(type, length), d, 0);
        }

        private long structure(Consumer<Members> variables) {
            Members m = new Members(owner);
            variables.accept(m);
            long type = owner.nextStructure++;
            owner.types.put(type, List.copyOf(m.members));
            return type;
        }

        /**
         * Adds a structure.
         *
         * @param name      the name
         * @param variables receives the members of the structure, and adds the variables
         * @return these members
         * @throws IllegalArgumentException if the name is used
         */
        public Members structure(String name, Consumer<Members> variables) {
            return add(name, PlusTypes.STRUCT, 12, 0, 0, List.of(), structure(variables));
        }

        /**
         * Adds an array of structures.
         *
         * @param name      the name
         * @param variables receives the members of one structure, and adds the variables
         * @param bounds    the first and the last index of each dimension
         * @return these members
         * @throws IllegalArgumentException if the name is used, or the bounds are not possible
         */
        public Members structures(String name, Consumer<Members> variables, int... bounds) {
            List<TypeMember.Dimension> d = dimensions(bounds);
            return add(name, PlusTypes.STRUCT, d.size() == 1 ? 13 : 14, 0, 0, d, structure(variables));
        }
    }
}
