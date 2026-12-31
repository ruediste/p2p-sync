package com.github.ruediste.p2psync.photo;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.YearMonth;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import com.github.ruediste.p2psync.device.Device;
import com.github.ruediste.p2psync.filesystem.VirtualFileSystem;
import com.github.ruediste.p2psync.filesystem.VirtualFileSystemException;
import com.github.ruediste.p2psync.filesystem.VirtualFileSystemException.Error;
import com.github.ruediste.p2psync.folder.SharedFolderFileSystem;
import com.github.ruediste.p2psync.identity.ProfileId;
import com.github.ruediste.p2psync.photo.PhotoContentStore.Kind;
import com.github.ruediste.p2psync.storage.FileTree;
import com.github.ruediste.p2psync.sync.DataPart;

/**
 * Adds the photos to the file system with the shared folders: the directory of each
 * profile contains {@code Photos/2026/12/}, with the photos of the library taken in this
 * month. They can only be read.
 *
 * <p>
 * Only shows the photos this device stores permanently. Otherwise, an application
 * creating thumbnails would download all of them.
 */
public final class PhotoFileSystem implements VirtualFileSystem {
    /** The name of the directory within the one of a profile. */
    public static final String DIRECTORY = "Photos";
    /** The handles of the folders are smaller. */
    private static final long FIRST_HANDLE = 1L << 62;
    /** The offset after {@link #DIRECTORY} when listing a profile. The folders have smaller ones. */
    private static final long LAST_OFFSET = 1L << 40;
    /** The number of photos read while holding the device lock. */
    private static final int STEP = 100;
    private static final long DAY_MILLIS = TimeUnit.DAYS.toMillis(1);
    private static final long MAX_OFFSET_MINUTES = TimeUnit.HOURS.toMinutes(18);
    private static final int MAX_CACHED_DIRECTORIES = 200;
    /** While a lot changes, reading the directories must not use most of the time. */
    private static final long MIN_REFRESH_NANOS = TimeUnit.SECONDS.toNanos(1);

    /** @param photo {@code null} for a directory */
    private record Item(String name, long inode, Photo photo) {
    }

    private record Photo(PhotoHash fullHash, long size, long takenAt) {
    }

    private record Directory(Map<String, Item> items, long version, long readNanos) {
    }

    private record Open(Item item, PhotoData data) {
    }

    private final Device device;
    private final SharedFolderFileSystem folders;
    private final long minRefreshNanos;
    private final AtomicLong nextHandle = new AtomicLong(FIRST_HANDLE);
    private final Map<Long, Open> handles = new ConcurrentHashMap<>();
    /** Increased when the directories could have changed. */
    private final AtomicLong version = new AtomicLong();
    /** By the names of the path, the last used at the end. Guarded by itself. */
    private final Map<List<String>, Directory> directories = new LinkedHashMap<>(16, 0.75f, true) {
        private static final long serialVersionUID = 1L;

        @Override
        protected boolean removeEldestEntry(Map.Entry<List<String>, Directory> eldest) {
            return size() > MAX_CACHED_DIRECTORIES;
        }
    };

    /** @param folders must not use the name {@link #DIRECTORY} for a folder */
    public PhotoFileSystem(Device device, SharedFolderFileSystem folders) {
        this(device, folders, MIN_REFRESH_NANOS);
    }

    /** @param minRefreshNanos how long a directory is not read again, even if it has changed */
    PhotoFileSystem(Device device, SharedFolderFileSystem folders, long minRefreshNanos) {
        this.device = device;
        this.folders = folders;
        this.minRefreshNanos = minRefreshNanos;
    }

    /** Has to be called when the device has changed. */
    public void invalidate() {
        version.incrementAndGet();
    }

    // ------------------------------------------------------------------
    // Paths
    // ------------------------------------------------------------------

    private static VirtualFileSystemException error(Error error) {
        return new VirtualFileSystemException(error);
    }

    private static List<String> split(String path) {
        return Arrays.stream(path.split("/")).filter(name -> !name.isEmpty()).toList();
    }

    private static boolean isPhotos(List<String> names) {
        return names.size() >= 2 && names.get(1).equals(DIRECTORY);
    }

    private static long inode(ProfileId profile, byte[]... parts) {
        var digest = DataPart.newDigest();
        digest.update(DIRECTORY.getBytes(StandardCharsets.UTF_8));
        digest.update(profile.bytes());
        for (byte[] part : parts)
            digest.update(part);
        // 0 and 1 have a special meaning
        return ByteBuffer.wrap(digest.digest()).getLong() | 2;
    }

    private static Item directory(ProfileId profile, String name, String path) {
        return new Item(name, inode(profile, path.getBytes(StandardCharsets.UTF_8)), null);
    }

    private Item resolve(List<String> names) {
        if (names.size() == 2)
            return directory(folders.profile(names.get(0)), DIRECTORY, "");
        var item = items(names.subList(0, names.size() - 1)).get(names.get(names.size() - 1));
        if (item == null)
            throw error(Error.NOT_FOUND);
        return item;
    }

    // ------------------------------------------------------------------
    // Reading the library
    // ------------------------------------------------------------------

    /** The content of a directory by name. */
    private Map<String, Item> items(List<String> names) {
        if (names.size() > 4)
            throw error(Error.NOT_A_DIRECTORY);
        long current = version.get();
        synchronized (directories) {
            var known = directories.get(names);
            if (known != null && (known.version == current || System.nanoTime() - known.readNanos < minRefreshNanos))
                return known.items;
        }
        var profile = folders.profile(names.get(0));
        var result = new LinkedHashMap<String, Item>();
        if (names.size() == 4) {
            readMonth(profile, month(names.get(2), names.get(3)), result);
        } else {
            for (var month : months(profile)) {
                String year = String.format("%04d", month.getYear());
                if (names.size() == 2) {
                    result.put(year, directory(profile, year, year));
                } else if (names.get(2).equals(year)) {
                    String name = String.format("%02d", month.getMonthValue());
                    result.put(name, directory(profile, name, year + "/" + name));
                }
            }
        }
        if (names.size() > 2 && result.isEmpty())
            throw error(Error.NOT_FOUND);
        synchronized (directories) {
            directories.put(names, new Directory(result, current, System.nanoTime()));
        }
        return result;
    }

    private static YearMonth month(String year, String month) {
        try {
            if (year.length() == 4 && month.length() == 2)
                return YearMonth.of(Integer.parseInt(year), Integer.parseInt(month));
        } catch (RuntimeException e) {
            // not a month
        }
        throw error(Error.NOT_FOUND);
    }

    private static long startMillis(YearMonth month) {
        return month.atDay(1).atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli();
    }

    /** The month at the place where the photo was taken. */
    private static YearMonth monthOf(PhotoEntry photo) {
        // damaged files can contain any value
        var offset = photo.utcOffsetMinutes();
        ZoneId zone = offset == null || Math.abs((long) offset) > MAX_OFFSET_MINUTES ? ZoneId.systemDefault()
                : ZoneOffset.ofTotalSeconds(offset * 60);
        return YearMonth.from(Instant.ofEpochMilli(photo.takenAt()).atZone(zone));
    }

    /** Whether this device stores the full file for the library. */
    private boolean isStored(PhotoSyncUnit library, PhotoEntry photo) {
        var store = device.photoContentStore();
        return store.isHeld(library.id, photo.fullHash(), Kind.FULL) && store.contains(photo.fullHash(), Kind.FULL);
    }

    /** The months with stored photos. Continues with the previous month once a photo is found. */
    private Iterable<YearMonth> months(ProfileId profile) {
        var result = new TreeSet<YearMonth>();
        PhotoStore.Position position = new PhotoStore.Position(Long.MAX_VALUE, PhotoHash.LOWEST);
        while (position != null) {
            var after = position;
            position = device.read(() -> {
                var library = device.findLibrary(profile);
                if (library == null)
                    return null;
                var step = library.photos.timeline(after, STEP);
                for (var next : step) {
                    var photo = library.photos.get(next.original());
                    if (photo == null || !isStored(library, photo))
                        continue;
                    result.add(monthOf(photo));
                    // the photos in between are of the same month, whatever their time zone is
                    var month = YearMonth.from(Instant.ofEpochMilli(next.time()).atZone(ZoneOffset.UTC));
                    long first = startMillis(month) + DAY_MILLIS;
                    if (next.time() >= first && next.time() < startMillis(month.plusMonths(1)) - DAY_MILLIS)
                        return new PhotoStore.Position(first, PhotoHash.LOWEST);
                }
                return step.size() < STEP ? null : step.get(step.size() - 1);
            });
        }
        return result;
    }

    private void readMonth(ProfileId profile, YearMonth month, Map<String, Item> result) {
        // with a day more on each side, as the month depends on the time zone
        long start = startMillis(month) - DAY_MILLIS;
        var photos = new ArrayList<PhotoEntry>();
        var position = new PhotoStore.Position(startMillis(month.plusMonths(1)) + DAY_MILLIS, PhotoHash.LOWEST);
        while (position != null) {
            var after = position;
            position = device.read(() -> {
                var library = device.findLibrary(profile);
                if (library == null)
                    return null;
                var step = library.photos.timeline(after, STEP);
                for (var next : step) {
                    if (next.time() < start)
                        return null;
                    var photo = library.photos.get(next.original());
                    if (photo != null && monthOf(photo).equals(month) && isStored(library, photo))
                        photos.add(photo);
                }
                return step.size() < STEP ? null : step.get(step.size() - 1);
            });
        }
        // the earliest first, so photos taken later do not change the names of the others
        for (int i = photos.size() - 1; i >= 0; i--) {
            var photo = photos.get(i);
            String name = uniqueName(photo, result);
            result.put(name, new Item(name, inode(profile, photo.id().toProto().toByteArray(), photo.fullHash().toProto().toByteArray()),
                    new Photo(photo.fullHash(), photo.fullSize(), photo.takenAt())));
        }
    }

    private static String uniqueName(PhotoEntry photo, Map<String, Item> used) {
        String name = photo.fileName();
        // with space for the number
        if (!FileTree.isValidName(name) || name.getBytes(StandardCharsets.UTF_8).length > FileTree.MAX_NAME_BYTES - 20)
            name = "photo." + photo.format().extension;
        int dot = name.lastIndexOf('.');
        String result = name;
        for (int number = 2; used.containsKey(result); number++)
            result = dot <= 0 ? name + " (" + number + ")"
                    : name.substring(0, dot) + " (" + number + ")" + name.substring(dot);
        return result;
    }

    // ------------------------------------------------------------------
    // Attributes and directories
    // ------------------------------------------------------------------

    private static Attributes attributes(Item item) {
        if (item.photo == null)
            return new Attributes(item.inode, true, 0555, 0, 0, 0);
        long time = TimeUnit.MILLISECONDS.toNanos(item.photo.takenAt);
        return new Attributes(item.inode, false, 0444, item.photo.size, time, time);
    }

    @Override
    public Attributes attributes(String path) {
        var names = split(path);
        return isPhotos(names) ? attributes(resolve(names)) : folders.attributes(path);
    }

    @Override
    public Attributes attributes(long handle) {
        return handle < FIRST_HANDLE ? folders.attributes(handle) : attributes(handle(handle).item);
    }

    @Override
    public void list(String path, long offset, DirectoryFiller filler) {
        var names = split(path);
        if (names.size() == 1) {
            listProfile(path, names.get(0), offset, filler);
            return;
        }
        if (!isPhotos(names)) {
            folders.list(path, offset, filler);
            return;
        }
        var directory = resolve(names);
        if (directory.photo != null)
            throw error(Error.NOT_A_DIRECTORY);
        long parent = attributes("/" + String.join("/", names.subList(0, names.size() - 1))).inode();
        var items = new ArrayList<Item>();
        items.add(new Item(".", directory.inode, null));
        items.add(new Item("..", parent, null));
        items.addAll(items(names).values());
        for (long i = offset; i < items.size(); i++) {
            var item = items.get((int) i);
            if (!filler.add(item.name, item.inode, item.photo == null, i + 1))
                return;
        }
    }

    /** The folders, followed by the photos. */
    private void listProfile(String path, String profile, long offset, DirectoryFiller filler) {
        if (offset >= LAST_OFFSET)
            return;
        boolean[] full = { false };
        folders.list(path, offset, (name, inode, isDirectory, next) -> {
            full[0] = !filler.add(name, inode, isDirectory, next);
            return !full[0];
        });
        if (!full[0])
            filler.add(DIRECTORY, directory(folders.profile(profile), DIRECTORY, "").inode, true, LAST_OFFSET);
    }

    @Override
    public Space space() {
        return folders.space();
    }

    // ------------------------------------------------------------------
    // Open files
    // ------------------------------------------------------------------

    @Override
    public long open(String path, boolean write, boolean truncate) {
        var names = split(path);
        if (!isPhotos(names))
            return folders.open(path, write, truncate);
        var item = resolve(names);
        if (item.photo == null)
            throw error(Error.IS_A_DIRECTORY);
        if (write || truncate)
            throw error(Error.ACCESS_DENIED);
        var data = device.photoContents.fullFile(item.photo.fullHash);
        if (data == null)
            throw error(Error.NOT_FOUND);
        long handle = nextHandle.getAndIncrement();
        handles.put(handle, new Open(item, data));
        return handle;
    }

    private Open handle(long handle) {
        var result = handles.get(handle);
        if (result == null)
            throw error(Error.BAD_HANDLE);
        return result;
    }

    @Override
    public byte[] read(long handle, long offset, int length) {
        if (handle < FIRST_HANDLE)
            return folders.read(handle, offset, length);
        var open = handle(handle);
        var result = new ByteArrayOutputStream();
        long end = Math.min(open.data.size(), offset + length);
        for (long position = offset; position < end;) {
            byte[] part = read(open, position, (int) (end - position));
            result.writeBytes(part);
            position += part.length;
        }
        return result.toByteArray();
    }

    private byte[] read(Open open, long offset, int length) {
        byte[] result;
        try {
            result = open.data.read(offset, length);
        } catch (RuntimeException e) {
            if (device.blockedBy() == null && device.photoContents.fullFile(open.item.photo.fullHash) == null)
                throw error(Error.STALE); // removed in the meantime
            throw e;
        }
        if (result.length == 0)
            throw error(Error.STALE);
        return result;
    }

    @Override
    public void flush(long handle) {
        if (handle < FIRST_HANDLE)
            folders.flush(handle);
    }

    @Override
    public void release(long handle) {
        if (handle < FIRST_HANDLE)
            folders.release(handle);
        else
            handles.remove(handle);
    }

    // ------------------------------------------------------------------
    // Changes, only possible in the folders
    // ------------------------------------------------------------------

    private static void checkFolder(String path) {
        if (isPhotos(split(path)))
            throw error(Error.ACCESS_DENIED);
    }

    private static void checkFolder(long handle) {
        if (handle >= FIRST_HANDLE)
            throw error(Error.ACCESS_DENIED);
    }

    @Override
    public long create(String path, int mode) {
        checkFolder(path);
        return folders.create(path, mode);
    }

    @Override
    public void write(long handle, long offset, ByteBuffer data) {
        checkFolder(handle);
        folders.write(handle, offset, data);
    }

    @Override
    public void truncate(String path, long size) {
        checkFolder(path);
        folders.truncate(path, size);
    }

    @Override
    public void truncate(long handle, long size) {
        checkFolder(handle);
        folders.truncate(handle, size);
    }

    @Override
    public void createDirectory(String path) {
        checkFolder(path);
        folders.createDirectory(path);
    }

    @Override
    public void deleteFile(String path) {
        checkFolder(path);
        folders.deleteFile(path);
    }

    @Override
    public void deleteDirectory(String path) {
        checkFolder(path);
        folders.deleteDirectory(path);
    }

    @Override
    public void rename(String from, String to, boolean replace) {
        checkFolder(from);
        checkFolder(to);
        folders.rename(from, to, replace);
    }

    @Override
    public void setMode(String path, int mode) {
        checkFolder(path);
        folders.setMode(path, mode);
    }

    @Override
    public void setModificationTime(String path, long nanos) {
        checkFolder(path);
        folders.setModificationTime(path, nanos);
    }
}
