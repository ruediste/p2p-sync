package com.github.ruediste.p2psync.storage;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.regex.Pattern;

import com.github.ruediste.p2psync.identity.ShortGuid;
import com.github.ruediste.p2psync.storage.BlockType.BlockRef;
import com.github.ruediste.p2psync.storage.DataStorage.Area;

/**
 * The files and directories of a shared folder, stored in a single
 * {@link BTree}. See {@code doc/shared-folder-storage.md}. The content of the
 * files is handled by {@link FileContent}.
 *
 * <p>
 * A directory can contain several entries with the same name, as they can be
 * created concurrently. They are stored with this name, but shown with
 * different
 * ones, see {@link DirectoryEntry#name()}.
 *
 * <p>
 * All times are passed as parameters, as the state has to be the same on all
 * devices. For the same reason, nothing depends on the order of the
 * {@link ShortGuid}s, which differs between the devices.
 */
public class FileTree {
    /** The root directory, which always exists. */
    public static final ShortGuid ROOT = new ShortGuid(0, 0);
    /** Prevents overflows. */
    public static final long MAX_FILE_SIZE = 1L << 62;
    public static final int MAX_NAME_BYTES = 255;

    private static final int KEY_SIZE = ShortGuid.LENGTH + 1 + Long.BYTES;
    /** The highest position of an entry in its directory. */
    private static final long MAX_INDEX = 0xFFFFFFFFL;

    private enum EntryType {
        /** Offset 0. The value is a serialized {@link Entry}. */
        HEADER,
        /**
         * Finds the entries of a directory by name. The offset consists of the hash of
         * the name and the index of the entry, each 32 bits. The value is empty.
         */
        DIR_ITEM,
        /** The offset is the index of the entry, the value a {@link Child}. */
        DIR_INDEX,
        /** The offset is the position in the file. See {@link FileContent}. */
        DATA;

        /** Has to be called with a valid key. */
        static EntryType of(byte[] key) {
            return values()[key[ShortGuid.LENGTH]];
        }
    }

    /** Identifies the trees containing files, see {@link SerializedTree}. */
    static final class Config extends BTreeConfig<byte[], byte[]> {
        private Config() {
            super(Area.META, KeyType.bytes(KEY_SIZE), new ValueType<>() {
                @Override
                public ByteBuffer serialize(byte[] key, byte[] value) {
                    return ByteBuffer.wrap(value);
                }

                @Override
                public byte[] deserialize(byte[] key, ByteBuffer buffer) {
                    byte[] result = new byte[buffer.remaining()];
                    buffer.get(result);
                    return result;
                }

                @Override
                public List<BlockRef> getReferencedBlocks(byte[] key, byte[] value, DataStorage storage) {
                    return EntryType.of(key) == EntryType.DATA ? FileContent.referencedBlocks(value) : List.of();
                }
            }, false);
        }
    }

    public static final BTreeConfig<byte[], byte[]> CONFIG = new Config();

    /**
     * A file or directory.
     *
     * @param index the position in the parent, in the order in which the entries
     *              were added
     * @param size  0 for a directory
     */
    public record Entry(ShortGuid guid, ShortGuid parent, long index, boolean directory, boolean executable,
            long size, long creationTime, long modificationTime) {
        private static final int LENGTH = 1 + ShortGuid.LENGTH + 4 * Long.BYTES;
        private static final int DIRECTORY = 1;
        private static final int EXECUTABLE = 2;

        private byte[] serialize() {
            var buffer = ByteBuffer.allocate(LENGTH)
                    .put((byte) ((directory ? DIRECTORY : 0) | (executable ? EXECUTABLE : 0)));
            parent.writeTo(buffer);
            return buffer.putLong(index).putLong(size).putLong(creationTime).putLong(modificationTime).array();
        }

        private static Entry deserialize(ShortGuid guid, byte[] value) {
            if (value.length != LENGTH)
                throw new IllegalStateException("Invalid header of " + guid);
            var buffer = ByteBuffer.wrap(value);
            int flags = buffer.get();
            return new Entry(guid, ShortGuid.from(buffer), buffer.getLong(), (flags & DIRECTORY) != 0,
                    (flags & EXECUTABLE) != 0, buffer.getLong(), buffer.getLong(), buffer.getLong());
        }

        private Entry withPosition(ShortGuid parent, long index) {
            return new Entry(guid, parent, index, directory, executable, size, creationTime, modificationTime);
        }

        private Entry withSize(long size) {
            return new Entry(guid, parent, index, directory, executable, size, creationTime, modificationTime);
        }

        private Entry withAttributes(boolean executable, long modificationTime) {
            return new Entry(guid, parent, index, directory, executable, size, creationTime, modificationTime);
        }
    }

    /**
     * An entry as shown to the user.
     *
     * @param name unique within the directory: if there are several entries with
     *             the
     *             same name, all but the first one have a number appended, such as
     *             {@code file (2).txt}
     */
    public record DirectoryEntry(String name, Entry entry) {
    }

    /** The value of a {@link EntryType#DIR_INDEX}. */
    private record Child(ShortGuid guid, String name) {
        byte[] serialize() {
            byte[] bytes = name.getBytes(StandardCharsets.UTF_8);
            return ByteBuffer.allocate(ShortGuid.LENGTH + bytes.length).put(guid.bytes()).put(bytes).array();
        }

        static Child deserialize(byte[] value) {
            if (value.length < ShortGuid.LENGTH)
                throw new IllegalStateException("Invalid directory entry");
            return new Child(ShortGuid.from(ByteBuffer.wrap(value)), new String(value, ShortGuid.LENGTH,
                    value.length - ShortGuid.LENGTH, StandardCharsets.UTF_8));
        }
    }

    private final BTree<byte[], byte[]> tree;
    private final FileContent content;

    public FileTree(DataStorage storage) {
        this(storage, 0);
    }

    public FileTree(DataStorage storage, long rootOffset) {
        tree = new BTree<>(storage, CONFIG, rootOffset);
        content = new FileContent(storage, tree);
    }

    public long getRootOffset() {
        return tree.rootOffset;
    }

    public void setRootOffset(long offset) {
        tree.rootOffset = offset;
    }

    /** Whether a name can be used for an entry. */
    public static boolean isValidName(String name) {
        byte[] bytes = name.getBytes(StandardCharsets.UTF_8);
        return !name.isEmpty() && bytes.length <= MAX_NAME_BYTES && !name.equals(".") && !name.equals("..")
                && name.indexOf('/') < 0 && name.indexOf('\0') < 0
                // unpaired surrogates would be replaced when storing the name
                && new String(bytes, StandardCharsets.UTF_8).equals(name);
    }

    // ------------------------------------------------------------------
    // Reading
    // ------------------------------------------------------------------

    /** The file or directory with the given id, {@code null} if it is missing. */
    public Entry get(ShortGuid guid) {
        byte[] header = tree.get(key(guid, EntryType.HEADER, 0));
        if (header != null)
            return Entry.deserialize(guid, header);
        // is only stored once it has been modified
        return guid.equals(ROOT) ? new Entry(ROOT, ROOT, 0, true, false, 0, 0, 0) : null;
    }

    /** The name as shown to the user, see {@link DirectoryEntry#name()}. */
    public String name(Entry entry) {
        return entry.guid.equals(ROOT) ? "" : displayName(entry.parent, entry.index, child(entry).name);
    }

    /**
     * The entries of a directory, in the order in which they were added.
     *
     * @param afterIndex only return entries after the one with this
     *                   {@link Entry#index()}, -1 to start with the first one
     * @param limit      the maximum number of entries
     * @return empty if the directory does not exist
     */
    public List<DirectoryEntry> list(ShortGuid directory, long afterIndex, int limit) {
        var result = new ArrayList<DirectoryEntry>();
        if (afterIndex >= MAX_INDEX)
            return result;
        var children = tree.rangeIterator(key(directory, EntryType.DIR_INDEX, afterIndex + 1),
                key(directory, EntryType.DATA, 0));
        while (result.size() < limit && children.hasNext()) {
            var next = children.next();
            var child = Child.deserialize(next.value);
            result.add(new DirectoryEntry(displayName(directory, offsetOf(next.key), child.name), get(child.guid)));
        }
        return result;
    }

    /**
     * Finds an entry of a directory by its name as shown to the user.
     *
     * @return {@code null} if it does not exist
     */
    public Entry lookup(ShortGuid directory, String name) {
        var indexes = indexes(directory, name);
        if (indexes.isEmpty()) {
            var numbered = NumberedName.parse(name);
            if (numbered == null)
                return null;
            indexes = indexes(directory, numbered.name);
            int position = position(directory, indexes, numbered);
            if (position < 0)
                return null;
            indexes = List.of(indexes.get(position));
        }
        return get(Child.deserialize(tree.get(key(directory, EntryType.DIR_INDEX, indexes.get(0)))).guid);
    }

    /** Reads the whole content of a small file. */
    public byte[] read(ShortGuid guid) {
        return read(guid, 0, Math.toIntExact(requireFile(guid).size));
    }

    /**
     * Reads at most {@code length} bytes starting at {@code offset}, less at the
     * end
     * of the file.
     */
    public byte[] read(ShortGuid guid, long offset, int length) {
        if (offset < 0 || length < 0)
            throw new IllegalArgumentException("Negative offset or length");
        long size = requireFile(guid).size;
        return content.read(guid, offset, (int) Math.max(0, Math.min(length, size - offset)));
    }

    // ------------------------------------------------------------------
    // Names
    // ------------------------------------------------------------------

    /** A name with a number, such as {@code file (2).txt}. */
    private record NumberedName(String name, int number) {
        private static final Pattern STEM = Pattern.compile("(.+) \\(([1-9][0-9]{0,8})\\)", Pattern.DOTALL);

        private static int extensionStart(String name) {
            int dot = name.lastIndexOf('.');
            return dot > 0 ? dot : name.length();
        }

        /** {@code null} if there is no number. */
        static NumberedName parse(String text) {
            int extension = extensionStart(text);
            var matcher = STEM.matcher(text.substring(0, extension));
            if (!matcher.matches())
                return null;
            var result = new NumberedName(matcher.group(1) + text.substring(extension),
                    Integer.parseInt(matcher.group(2)));
            return result.number >= 2 && result.toString().equals(text) ? result : null;
        }

        @Override
        public String toString() {
            int extension = extensionStart(name);
            return name.substring(0, extension) + " (" + number + ")" + name.substring(extension);
        }
    }

    private String displayName(ShortGuid directory, long index, String name) {
        var indexes = indexes(directory, name);
        int position = indexes.indexOf(index);
        if (position < 0)
            throw new IllegalStateException("The name of a directory entry is missing");
        if (position == 0)
            return name;
        var names = numberedNames(directory, name, position);
        return names.get(names.size() - 1).toString();
    }

    /** The position of the entry shown with the given name, -1 if none is. */
    private int position(ShortGuid directory, List<Long> indexes, NumberedName name) {
        // the number is at least as high as the position
        int count = Math.min(indexes.size() - 1, name.number);
        int position = numberedNames(directory, name.name, count).indexOf(name);
        return position < 0 ? -1 : position + 1;
    }

    /**
     * The names shown for the entries with the same name after the first one. Skips
     * those which are used as name of another entry.
     */
    private List<NumberedName> numberedNames(ShortGuid directory, String name, int count) {
        var result = new ArrayList<NumberedName>();
        for (int number = 2; result.size() < count; number++) {
            var candidate = new NumberedName(name, number);
            if (indexes(directory, candidate.toString()).isEmpty())
                result.add(candidate);
        }
        return result;
    }

    /** The positions of the entries stored with the given name, in order. */
    private List<Long> indexes(ShortGuid directory, String name) {
        long first = itemOffset(name, 0);
        var result = new ArrayList<Long>();
        var items = tree.rangeIterator(key(directory, EntryType.DIR_ITEM, first),
                key(directory, EntryType.DIR_INDEX, 0));
        while (items.hasNext()) {
            long offset = offsetOf(items.next().key);
            long index = offset & MAX_INDEX;
            if (offset - index != first)
                break;
            // the hash can be the same for different names
            if (Child.deserialize(tree.get(key(directory, EntryType.DIR_INDEX, index))).name.equals(name))
                result.add(index);
        }
        return result;
    }

    private static long itemOffset(String name, long index) {
        return (long) nameHash(name) << 32 | index;
    }

    /** It is difficult to find many names with the same hash. */
    private static int nameHash(String name) {
        try {
            return ByteBuffer.wrap(MessageDigest.getInstance("SHA-256")
                    .digest(name.getBytes(StandardCharsets.UTF_8))).getInt();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private Child child(Entry entry) {
        return Child.deserialize(tree.get(key(entry.parent, EntryType.DIR_INDEX, entry.index)));
    }

    // ------------------------------------------------------------------
    // Changes
    // ------------------------------------------------------------------

    /**
     * Creates an empty file or directory.
     *
     * @param guid must not have been used before
     * @param time the creation and modification time, and the new modification time
     *             of the parent directory
     * @return false if the parent directory does not exist. Nothing is changed in
     *         this case.
     */
    public boolean create(ShortGuid parent, ShortGuid guid, String name, boolean directory, boolean executable,
            long time) {
        checkName(name);
        if (get(guid) != null)
            throw new IllegalArgumentException("The id exists already: " + guid);
        if (!isDirectory(parent))
            return false;
        put(new Entry(guid, parent, addChild(parent, new Child(guid, name), time), directory, executable, 0, time,
                time));
        return true;
    }

    /**
     * Moves a file or directory to another directory, renames it, or both. Its own
     * modification time does not change.
     *
     * @param time the new modification time of the directories
     * @return false if the entry or the directory does not exist, or a directory
     *         would be moved into itself. Nothing is changed in this case.
     */
    public boolean move(ShortGuid guid, ShortGuid newParent, String newName, long time) {
        checkName(newName);
        Entry entry = get(guid);
        if (entry == null || guid.equals(ROOT) || !isDirectory(newParent)
                || entry.directory && isWithin(newParent, guid))
            return false;
        if (entry.parent.equals(newParent) && child(entry).name.equals(newName))
            return true;
        removeChild(entry, time);
        put(entry.withPosition(newParent, addChild(newParent, new Child(guid, newName), time)));
        return true;
    }

    /**
     * Moves the content and the attributes of a file to another one, and deletes
     * the
     * first one.
     *
     * @return false if this is not possible. Nothing is changed in this case.
     */
    public boolean replace(ShortGuid replaced, ShortGuid guid, long time) {
        Entry target = get(replaced);
        Entry source = get(guid);
        if (target == null || source == null || target.directory || source.directory || replaced.equals(guid))
            return false;
        content.remove(replaced, 0, Long.MAX_VALUE);
        content.move(guid, replaced);
        put(target.withSize(source.size).withAttributes(source.executable, source.modificationTime));
        delete(guid, time);
        return true;
    }

    /** Deletes a file, or a directory with everything in it. */
    public boolean delete(ShortGuid guid, long time) {
        Entry entry = get(guid);
        if (entry == null || guid.equals(ROOT))
            return false;
        // a directory can contain any number of files, and any number of levels
        Entry current = entry;
        while (true) {
            var children = list(current.guid, -1, 1);
            if (!children.isEmpty()) {
                current = children.get(0).entry;
                continue;
            }
            content.remove(current.guid, 0, Long.MAX_VALUE);
            tree.remove(key(current.guid, EntryType.HEADER, 0));
            if (current == entry)
                break;
            Entry removed = current;
            current = current.parent.equals(entry.guid) ? entry : get(current.parent);
            removeChild(removed);
        }
        removeChild(entry, time);
        return true;
    }

    /** @throws IllegalArgumentException if the entry does not exist */
    public void setAttributes(ShortGuid guid, boolean executable, long modificationTime) {
        Entry entry = get(guid);
        if (entry == null)
            throw new IllegalArgumentException("Does not exist: " + guid);
        put(entry.withAttributes(executable, modificationTime));
    }

    /**
     * Writes a range, extending the file if necessary. Does not change the
     * modification time, as all other methods changing the content.
     */
    public void write(ShortGuid guid, long offset, byte[] data) {
        extend(guid, offset, data.length);
        content.write(guid, offset, data);
    }

    /**
     * Writes a range of a blob in the same storage to a file, extending it if
     * necessary. The data is shared, not copied.
     */
    public <K> void copyFrom(BlobPartMap<K> source, K key, int part, long sourceOffset, long length, ShortGuid guid,
            long offset) {
        if (sourceOffset < 0 || length < 0 || length > source.length(key, part) - sourceOffset)
            throw new IllegalArgumentException("The range is not within the blob");
        extend(guid, offset, length);
        source.copyTo(key, part, sourceOffset, length, content, guid, offset);
    }

    private void extend(ShortGuid guid, long offset, long length) {
        if (offset < 0 || offset > MAX_FILE_SIZE - length)
            throw new IllegalArgumentException("Invalid offset " + offset);
        Entry file = requireFile(guid);
        if (length > 0 && offset + length > file.size)
            put(file.withSize(offset + length));
    }

    /** Shortens or extends a file. If it is extended, the new part is a hole. */
    public void truncate(ShortGuid guid, long newSize) {
        if (newSize < 0 || newSize > MAX_FILE_SIZE)
            throw new IllegalArgumentException("Invalid size " + newSize);
        Entry file = requireFile(guid);
        if (newSize < file.size)
            content.remove(guid, newSize, file.size);
        if (newSize != file.size)
            put(file.withSize(newSize));
    }

    private Entry requireFile(ShortGuid guid) {
        Entry entry = get(guid);
        if (entry == null || entry.directory)
            throw new IllegalArgumentException("Not a file: " + guid);
        return entry;
    }

    private static void checkName(String name) {
        if (!isValidName(name))
            throw new IllegalArgumentException("Invalid name");
    }

    private boolean isDirectory(ShortGuid guid) {
        Entry entry = get(guid);
        return entry != null && entry.directory;
    }

    /** Whether an entry is the given directory, or in it at any level. */
    private boolean isWithin(ShortGuid guid, ShortGuid directory) {
        while (!guid.equals(directory)) {
            if (guid.equals(ROOT))
                return false;
            guid = get(guid).parent;
        }
        return true;
    }

    private void put(Entry entry) {
        tree.put(key(entry.guid, EntryType.HEADER, 0), entry.serialize());
    }

    private void touch(ShortGuid directory, long time) {
        Entry entry = get(directory);
        put(entry.withAttributes(entry.executable, time));
    }

    /** Returns the index of the new entry. */
    private long addChild(ShortGuid directory, Child child, long time) {
        var last = tree.lowerEntry(key(directory, EntryType.DATA, 0));
        long index = last != null && hasPrefix(last.key, directory, EntryType.DIR_INDEX) ? offsetOf(last.key) + 1 : 0;
        if (index > MAX_INDEX)
            throw new IllegalStateException("The directory has too many entries: " + directory);
        tree.put(key(directory, EntryType.DIR_INDEX, index), child.serialize());
        tree.put(key(directory, EntryType.DIR_ITEM, itemOffset(child.name, index)), new byte[0]);
        touch(directory, time);
        return index;
    }

    private void removeChild(Entry entry, long time) {
        removeChild(entry);
        touch(entry.parent, time);
    }

    private void removeChild(Entry entry) {
        tree.remove(key(entry.parent, EntryType.DIR_ITEM, itemOffset(child(entry).name, entry.index)));
        tree.remove(key(entry.parent, EntryType.DIR_INDEX, entry.index));
    }

    // ------------------------------------------------------------------
    // Transfer to another device
    // ------------------------------------------------------------------

    /** The key of the next tree entry, see {@link BTree#higherKey}. */
    public byte[] higherKey(byte[] key) {
        return tree.higherKey(key);
    }

    /**
     * Whether a tree entry received from another device matches the others: each file
     * or directory is in an existing directory, there are no cycles, the names are
     * valid, and the content is not longer than the file.
     *
     * @throws IllegalStateException if it is malformed
     */
    public boolean isValid(byte[] key) {
        var guid = guidOf(key);
        long offset = offsetOf(key);
        byte[] value = tree.get(key);
        Entry entry = get(guid);
        if (entry == null)
            return false;
        return switch (EntryType.of(key)) {
            case HEADER -> offset == 0 && isValid(entry);
            case DIR_ITEM -> {
                byte[] child = tree.get(key(guid, EntryType.DIR_INDEX, offset & MAX_INDEX));
                yield value.length == 0 && child != null
                        && itemOffset(Child.deserialize(child).name, offset & MAX_INDEX) == offset;
            }
            case DIR_INDEX -> {
                var child = Child.deserialize(value);
                Entry childEntry = get(child.guid);
                yield offset >= 0 && offset <= MAX_INDEX && entry.directory && isValidName(child.name)
                        && !child.guid.equals(ROOT) && childEntry != null && childEntry.parent.equals(guid)
                        && childEntry.index == offset
                        && tree.contains(key(guid, EntryType.DIR_ITEM, itemOffset(child.name, offset)));
            }
            case DATA -> !entry.directory && offset >= 0
                    && offset <= entry.size - FileContent.segmentLength(value);
        };
    }

    private boolean isValid(Entry entry) {
        if (entry.size < 0 || entry.size > MAX_FILE_SIZE || entry.directory && entry.size != 0)
            return false;
        if (entry.guid.equals(ROOT))
            return entry.directory && entry.parent.equals(ROOT);
        byte[] child = tree.get(key(entry.parent, EntryType.DIR_INDEX, entry.index));
        if (child == null || !Child.deserialize(child).guid.equals(entry.guid) || !isDirectory(entry.parent))
            return false;
        if (!entry.directory)
            return true;
        var visited = new HashSet<ShortGuid>();
        for (Entry current = entry; !current.guid.equals(ROOT); current = get(current.parent)) {
            if (!visited.add(current.guid) || get(current.parent) == null)
                return false;
        }
        return true;
    }

    // ------------------------------------------------------------------
    // Keys
    // ------------------------------------------------------------------

    static boolean isValidKey(byte[] key) {
        return key.length == KEY_SIZE && key[ShortGuid.LENGTH] >= 0
                && key[ShortGuid.LENGTH] < EntryType.values().length;
    }

    static boolean isDataKey(byte[] key) {
        return EntryType.of(key) == EntryType.DATA;
    }

    static byte[] dataKey(ShortGuid guid, long offset) {
        return key(guid, EntryType.DATA, offset);
    }

    static boolean isDataKey(byte[] key, ShortGuid guid) {
        return hasPrefix(key, guid, EntryType.DATA);
    }

    private static byte[] key(ShortGuid guid, EntryType type, long offset) {
        return ByteBuffer.allocate(KEY_SIZE).put(guid.bytes()).put((byte) type.ordinal()).putLong(offset).array();
    }

    /** The file or directory a tree entry belongs to. */
    public static ShortGuid guidOf(byte[] key) {
        return ShortGuid.from(ByteBuffer.wrap(key));
    }

    static long offsetOf(byte[] key) {
        return ByteBuffer.wrap(key).getLong(ShortGuid.LENGTH + 1);
    }

    private static boolean hasPrefix(byte[] key, ShortGuid guid, EntryType type) {
        return EntryType.of(key) == type && Objects.equals(guidOf(key), guid);
    }
}
