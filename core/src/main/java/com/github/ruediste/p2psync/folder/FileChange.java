package com.github.ruediste.p2psync.folder;

import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiFunction;
import java.util.function.Consumer;

import com.github.ruediste.p2psync.device.Device;
import com.github.ruediste.p2psync.identity.FullGuid;
import com.github.ruediste.p2psync.identity.ProfileId;
import com.github.ruediste.p2psync.storage.FileTree;
import com.github.ruediste.p2psync.sync.DataPart;
import com.google.protobuf.ByteString;

/**
 * Collects the changes of the content of a file, which are then recorded as a
 * single operation. Thread safe. Must not be used while holding the device lock.
 *
 * <p>
 * The data is only appended, so its hash is calculated while collecting it.
 * Data which is overwritten remains part of the operation. Small writes are
 * combined in memory, and then stored in the pending data of the folder, see
 * {@link SharedFolderSyncUnit#writePending}. The operation takes over this data
 * without copying it.
 */
public final class FileChange {
    /**
     * The amount of data stored at once. The size of an external extent block, so
     * large files need few references.
     */
    static final int BLOCK_SIZE = 2 * 1024 * 1024;
    private static final int INITIAL_BUFFER_SIZE = 64 * 1024;

    /** Limits the memory used by several changes together. */
    public static final class MemoryLimit {
        private final long limit;
        private final AtomicLong used = new AtomicLong();

        public MemoryLimit(long limit) {
            this.limit = limit;
        }

        private boolean tryAcquire(long amount) {
            if (used.addAndGet(amount) <= limit)
                return true;
            used.addAndGet(-amount);
            return false;
        }

        /** The amount of memory in use, in bytes. */
        long used() {
            return used.get();
        }
    }

    /** A part of the file which has been written, and where the data is. */
    private record Segment(long length, long position) {
    }

    private final Device device;
    private final FullGuid folder;
    private final MemoryLimit memoryLimit;

    /**
     * How the size of the file changes.
     *
     * @param truncateTo  {@code null} to keep the size
     * @param minimumSize the size the file has at least due to the ranges
     */
    private record SizeChange(Long truncateTo, long minimumSize) {
        static final SizeChange NONE = new SizeChange(null, 0);
    }

    /** Volatile, so it is available without a lock. */
    private volatile SizeChange sizeChange = SizeChange.NONE;
    private volatile long lastChangeNanos;
    private final List<FileRange> ranges = new ArrayList<>();
    /**
     * The latest data of each position of the file by offset, without overlaps.
     */
    private final TreeMap<Long, Segment> segments = new TreeMap<>();

    /** {@code null} if nothing has been stored yet. */
    private Long pendingKey;
    private long storedLength;
    private MessageDigest digest = DataPart.newDigest();
    /** The data following the stored one. */
    private byte[] buffer = new byte[0];
    private int buffered;

    FileChange(Device device, FullGuid folder, MemoryLimit memoryLimit) {
        this.device = device;
        this.folder = folder;
        this.memoryLimit = memoryLimit;
    }

    /**
     * Whether there is nothing to be recorded. Can be used while holding the device
     * lock.
     */
    public boolean isEmpty() {
        return sizeChange.equals(SizeChange.NONE);
    }

    /**
     * When something has been added the last time, which becomes the modification
     * time of the file. Can be used while holding the device lock.
     */
    public long lastChangeNanos() {
        return lastChangeNanos;
    }

    // ------------------------------------------------------------------
    // Collecting
    // ------------------------------------------------------------------

    /**
     * Whether data can be added at the given offset. Otherwise, the change has to
     * be
     * recorded before, as the size of an operation is limited.
     */
    public synchronized boolean canWrite(long offset) {
        return ranges.size() < SharedFolderOperations.MAX_RANGES || continuesLastRange(offset);
    }

    private boolean continuesLastRange(long offset) {
        return !ranges.isEmpty()
                && ranges.get(ranges.size() - 1).offset() + ranges.get(ranges.size() - 1).length() == offset;
    }

    /** Adds data, see {@link #canWrite}. */
    public synchronized void write(long offset, byte[] data) {
        if (data.length == 0)
            return;
        if (offset < 0 || offset > FileTree.MAX_FILE_SIZE - data.length)
            throw new IllegalArgumentException("Invalid offset " + offset);
        if (!canWrite(offset))
            throw new IllegalStateException("The change has to be recorded first");
        long position = storedLength + buffered;
        append(data);
        if (continuesLastRange(offset)) {
            var last = ranges.remove(ranges.size() - 1);
            ranges.add(new FileRange(last.offset(), last.length() + data.length));
        } else
            ranges.add(new FileRange(offset, data.length));
        addSegment(offset, new Segment(data.length, position));
        sizeChange = new SizeChange(sizeChange.truncateTo, Math.max(sizeChange.minimumSize, offset + data.length));
        lastChangeNanos = SharedFolderStore.nowNanos();
    }

    private void addSegment(long offset, Segment segment) {
        long end = offset + segment.length;
        var previous = segments.lowerEntry(offset);
        if (previous != null) {
            long start = previous.getKey();
            Segment value = previous.getValue();
            long previousEnd = start + value.length;
            if (previousEnd == offset && value.position + value.length == segment.position) {
                removeSegments(offset, end);
                segments.put(start, new Segment(value.length + segment.length, value.position));
                return;
            }
            if (previousEnd > offset) {
                segments.put(start, new Segment(offset - start, value.position));
                if (previousEnd > end)
                    segments.put(end, new Segment(previousEnd - end, value.position + end - start));
            }
        }
        removeSegments(offset, end);
        segments.put(offset, segment);
    }

    /** Removes what is within a range, no segment starts before and reaches it. */
    private void removeSegments(long offset, long end) {
        var last = segments.lowerEntry(end);
        if (last != null && last.getKey() >= offset) {
            long lastEnd = last.getKey() + last.getValue().length;
            if (lastEnd > end)
                segments.put(end, new Segment(lastEnd - end, last.getValue().position + end - last.getKey()));
        }
        segments.subMap(offset, end).clear();
    }

    private void append(byte[] data) {
        int offset = 0;
        while (offset < data.length) {
            // aligned again after storing less than a block
            int capacity = (int) (BLOCK_SIZE - storedLength % BLOCK_SIZE);
            if (buffered == buffer.length && !growBuffer(capacity)) {
                store();
                continue;
            }
            int length = Math.min(data.length - offset, Math.min(buffer.length, capacity) - buffered);
            System.arraycopy(data, offset, buffer, buffered, length);
            buffered += length;
            offset += length;
            if (buffered == capacity)
                store();
        }
    }

    /** Returns false if the data has to be stored instead. */
    private boolean growBuffer(int capacity) {
        int size = Math.min(BLOCK_SIZE, Math.max(INITIAL_BUFFER_SIZE, buffer.length * 2));
        if (buffered >= capacity || size == buffer.length)
            return false;
        // the first part is always available, otherwise nothing could be collected
        if (!memoryLimit.tryAcquire(size - buffer.length)) {
            if (buffer.length > 0)
                return false;
            memoryLimit.used.addAndGet(size);
        }
        buffer = Arrays.copyOf(buffer, size);
        return true;
    }

    /** Moves the data in memory to the storage. */
    public synchronized void store() {
        if (buffered > 0)
            device.modifySilently(() -> {
                storeBuffer(unit());
                return null;
            });
        releaseBuffer();
    }

    private void storeBuffer(SharedFolderSyncUnit unit) {
        if (buffered == 0)
            return;
        if (pendingKey == null)
            pendingKey = unit.nextPendingKey();
        unit.writePending(pendingKey, storedLength, Arrays.copyOf(buffer, buffered));
        digest.update(buffer, 0, buffered);
        storedLength += buffered;
        buffered = 0;
    }

    private void releaseBuffer() {
        memoryLimit.used.addAndGet(-buffer.length);
        buffer = new byte[0];
    }

    /**
     * Shortens or extends the file.
     *
     * @return false if the change has to be recorded before, as the new size has to
     *         be applied after it
     */
    public synchronized boolean truncate(long size) {
        if (size < 0 || size > FileTree.MAX_FILE_SIZE)
            throw new IllegalArgumentException("Invalid size " + size);
        if (size == 0)
            discard(); // nothing of it remains
        else if (!ranges.isEmpty() || sizeChange.truncateTo != null && size > sizeChange.truncateTo)
            return false;
        sizeChange = new SizeChange(size, 0);
        lastChangeNanos = SharedFolderStore.nowNanos();
        return true;
    }

    // ------------------------------------------------------------------
    // Reading
    // ------------------------------------------------------------------

    /**
     * The size of the file, given the one without this change. Can be used while
     * holding the device lock.
     */
    public long size(long size) {
        var change = sizeChange;
        return Math.max(change.truncateTo == null ? size : change.truncateTo, change.minimumSize);
    }

    /**
     * Reads from a file as if this change had been recorded. Returns less than
     * requested at the end of the file.
     */
    public synchronized byte[] read(FullGuid file, long offset, int length) {
        return device.read(() -> {
            var unit = unit();
            var entry = unit.files.require(file);
            byte[] result = new byte[(int) Math.max(0, Math.min(length, size(entry.size()) - offset))];
            long end = offset + result.length;
            Long truncateTo = sizeChange.truncateTo;
            long existing = Math.min(end, truncateTo == null ? entry.size() : Math.min(truncateTo, entry.size()));
            if (existing > offset) {
                byte[] data = unit.files.read(file, offset, (int) (existing - offset));
                System.arraycopy(data, 0, result, 0, data.length);
            }
            Long first = segments.floorKey(offset);
            for (var written : segments.subMap(first == null ? offset : first, true, Math.max(offset, end), false)
                    .entrySet()) {
                long from = Math.max(offset, written.getKey());
                long to = Math.min(end, written.getKey() + written.getValue().length);
                if (from < to)
                    readData(unit, written.getValue().position + from - written.getKey(), result, (int) (from - offset),
                            (int) (to - from));
            }
            return result;
        });
    }

    private void readData(SharedFolderSyncUnit unit, long position, byte[] target, int offset, int length) {
        int stored = (int) Math.max(0, Math.min(length, storedLength - position));
        if (stored > 0)
            System.arraycopy(unit.readPending(pendingKey, position, stored), 0, target, offset, stored);
        if (stored < length)
            System.arraycopy(buffer, (int) (position + stored - storedLength), target, offset + stored,
                    length - stored);
    }

    // ------------------------------------------------------------------
    // Recording
    // ------------------------------------------------------------------

    /**
     * Records the change of an existing file. Afterwards, further changes can be
     * collected. Does nothing if this change is empty.
     *
     * @throws NoSuchElementException if the file has been deleted. The change is
     *                                kept.
     */
    public synchronized void record(ProfileId profile, FullGuid file) {
        if (!isEmpty())
            record(unit -> unit.files.checkCanWrite(profile, file), (unit, data) -> {
                unit.files.write(profile, file, sizeChange.truncateTo, ranges, pendingKey, data, lastChangeNanos);
                return null;
            });
    }

    /**
     * Creates a file with the data collected, which has to start at the beginning
     * of the file and must not have gaps. Returns the id of the file.
     */
    synchronized FullGuid recordNew(ProfileId profile, FullGuid directory, String name, boolean executable,
            Long modificationNanos) {
        if (sizeChange.truncateTo != null || ranges.size() > 1 || !ranges.isEmpty() && ranges.get(0).offset() != 0)
            throw new IllegalStateException("Not the content of a new file");
        return record(unit -> unit.files.checkCanCreate(profile, directory, name), (unit, data) -> unit.files
                .createFile(profile, directory, name, executable, modificationNanos, pendingKey, data));
    }

    private <T> T record(Consumer<SharedFolderSyncUnit> check, BiFunction<SharedFolderSyncUnit, DataPart, T> recorder) {
        T result = device.modify(() -> {
            var unit = unit();
            check.accept(unit);
            storeBuffer(unit);
            return recorder.apply(unit, storedLength == 0 ? null
                    : new DataPart(storedLength, ByteString.copyFrom(digest.digest())));
        });
        reset();
        return result;
    }

    /** Discards everything collected so far. */
    public synchronized void discard() {
        if (pendingKey != null)
            device.modifySilently(() -> {
                // not available anymore if the folder has been removed
                if (device.findFolder(folder) != null)
                    device.findFolder(folder).removePending(pendingKey);
                return null;
            });
        reset();
    }

    private void reset() {
        sizeChange = SizeChange.NONE;
        ranges.clear();
        segments.clear();
        pendingKey = null;
        storedLength = 0;
        digest = DataPart.newDigest();
        buffered = 0;
        releaseBuffer();
    }

    private SharedFolderSyncUnit unit() {
        var unit = device.findFolder(folder);
        if (unit == null)
            throw new NoSuchElementException("The folder is not available on this device");
        return unit;
    }
}
