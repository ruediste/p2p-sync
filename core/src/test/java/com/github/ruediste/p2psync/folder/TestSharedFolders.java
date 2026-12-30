package com.github.ruediste.p2psync.folder;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import com.github.ruediste.p2psync.device.Device;
import com.github.ruediste.p2psync.identity.FullGuid;
import com.github.ruediste.p2psync.identity.ProfileId;
import com.github.ruediste.p2psync.sync.DataPart;

/** Helpers for tests with shared folders. */
public final class TestSharedFolders {
    private TestSharedFolders() {
    }

    /** Creates a folder and adds it to the list of the profile. */
    public static FullGuid create(Device device, ProfileId profile, String label) {
        return device.modify(() -> {
            var unit = device.createFolder(profile);
            device.profileSyncUnit(profile).folders.set(unit.id, label);
            return unit.id;
        });
    }

    /** Stores data for an operation, {@code null} if there is none. */
    static Long pending(SharedFolderSyncUnit unit, byte[] data) {
        if (data.length == 0)
            return null;
        long key = unit.nextPendingKey();
        unit.writePending(key, 0, data);
        return key;
    }

    private static DataPart describe(byte[] data) {
        return data.length == 0 ? null : DataPart.of(data);
    }

    public static FullGuid createFile(SharedFolderSyncUnit unit, ProfileId profile, FullGuid parent, String name,
            byte[] content) {
        return unit.files.createFile(profile, parent, name, false, null, pending(unit, content), describe(content));
    }

    /** @param data the data of all ranges one after the other */
    public static void write(SharedFolderSyncUnit unit, ProfileId profile, FullGuid file, Long truncateTo,
            List<FileRange> ranges, byte[] data) {
        unit.files.write(profile, file, truncateTo, ranges, pending(unit, data), describe(data),
                SharedFolderStore.nowNanos());
    }

    /**
     * Describes all files and directories, in the order in which they are listed.
     */
    public static String describe(SharedFolderSyncUnit unit) {
        var lines = new ArrayList<String>();
        var root = unit.files.get(SharedFolderStore.ROOT);
        lines.add("root " + root.modificationNanos());
        describe(unit, SharedFolderStore.ROOT, lines);
        unit.members.profiles().stream().sorted().forEach(profile -> lines.add(profile + " "
                + unit.members.role(profile)));
        return String.join("\n", lines);
    }

    private static void describe(SharedFolderSyncUnit unit, FullGuid directory, List<String> lines) {
        for (var entry : unit.files.list(directory, -1, Integer.MAX_VALUE)) {
            lines.add(entry + (entry.directory() ? ""
                    : " " + Arrays.hashCode(unit.files.read(entry.id(), 0, Math.toIntExact(entry.size())))));
            if (entry.directory())
                describe(unit, entry.id(), lines);
        }
    }
}
