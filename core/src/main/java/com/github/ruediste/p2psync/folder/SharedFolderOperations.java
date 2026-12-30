package com.github.ruediste.p2psync.folder;

import java.util.List;

import com.github.ruediste.p2psync.identity.FullGuid;
import com.github.ruediste.p2psync.identity.ProfileId;
import com.github.ruediste.p2psync.proto.Common.GuidProto;
import com.github.ruediste.p2psync.proto.SharedFolder.FileCreateOperationProto;
import com.github.ruediste.p2psync.proto.SharedFolder.FileDeleteOperationProto;
import com.github.ruediste.p2psync.proto.SharedFolder.FileModifyOperationProto;
import com.github.ruediste.p2psync.proto.SharedFolder.FileMoveOperationProto;
import com.github.ruediste.p2psync.proto.SharedFolder.FileRangeProto;
import com.github.ruediste.p2psync.proto.SharedFolder.FileWriteOperationProto;
import com.github.ruediste.p2psync.proto.SharedFolder.SharedFolderMemberRemoveOperationProto;
import com.github.ruediste.p2psync.proto.SharedFolder.SharedFolderMemberSetOperationProto;
import com.github.ruediste.p2psync.proto.SharedFolder.SharedFolderOperationProto;
import com.github.ruediste.p2psync.storage.FileTree;
import com.github.ruediste.p2psync.sync.DataPart;

/** Creates and checks the operations changing the files of a folder. */
final class SharedFolderOperations {
    /**
     * Limits the size of an operation object, and the time needed to apply it while
     * holding the device lock.
     */
    static final int MAX_RANGES = 10_000;

    private SharedFolderOperations() {
    }

    /**
     * The id of a directory, {@link SharedFolderStore#ROOT} if it is absent.
     *
     * @throws IllegalArgumentException if it is malformed
     */
    static FullGuid parent(boolean present, GuidProto id) {
        return present ? FullGuid.fromProto(id) : SharedFolderStore.ROOT;
    }

    /**
     * @param modificationNanos {@code null} to use the time of the change
     * @param content           {@code null} if there is none
     */
    static SharedFolderOperationProto create(FullGuid id, FullGuid parent, String name, boolean directory,
            boolean executable, long timeNanos, Long modificationNanos, DataPart content) {
        var create = FileCreateOperationProto.newBuilder().setId(id.toProto()).setName(name).setDirectory(directory)
                .setExecutable(executable).setTimeNanos(timeNanos);
        if (!parent.equals(SharedFolderStore.ROOT))
            create.setParentId(parent.toProto());
        if (modificationNanos != null)
            create.setModificationNanos(modificationNanos);
        if (content != null)
            create.setContent(content.toProto());
        return SharedFolderOperationProto.newBuilder().setCreate(create).build();
    }

    /**
     * @param truncateTo {@code null} to keep the size
     * @param data       {@code null} if there are no ranges
     */
    static SharedFolderOperationProto write(FullGuid id, Long truncateTo, List<FileRange> ranges, DataPart data,
            long timeNanos) {
        var write = FileWriteOperationProto.newBuilder().setId(id.toProto()).setTimeNanos(timeNanos);
        if (truncateTo != null)
            write.setTruncateTo(truncateTo);
        for (var range : ranges)
            write.addRanges(FileRangeProto.newBuilder().setOffset(range.offset()).setLength(range.length()));
        if (data != null)
            write.setData(data.toProto());
        return SharedFolderOperationProto.newBuilder().setWrite(write).build();
    }

    /** Attributes which are {@code null} are not changed. */
    static SharedFolderOperationProto modify(FullGuid id, Long modificationNanos, Boolean executable) {
        var modify = FileModifyOperationProto.newBuilder().setId(id.toProto());
        if (modificationNanos != null)
            modify.setModificationNanos(modificationNanos);
        if (executable != null)
            modify.setExecutable(executable);
        return SharedFolderOperationProto.newBuilder().setModify(modify).build();
    }

    static SharedFolderOperationProto move(FullGuid id, FullGuid parent, String name, long timeNanos) {
        var move = FileMoveOperationProto.newBuilder().setId(id.toProto()).setName(name).setTimeNanos(timeNanos);
        if (!parent.equals(SharedFolderStore.ROOT))
            move.setParentId(parent.toProto());
        return SharedFolderOperationProto.newBuilder().setMove(move).build();
    }

    /** Moves the content of a file to another one, and deletes the first one. */
    static SharedFolderOperationProto replace(FullGuid replaced, FullGuid parent, String name, FullGuid id,
            long timeNanos) {
        var result = move(id, parent, name, timeNanos).toBuilder();
        result.getMoveBuilder().setReplacedId(replaced.toProto());
        return result.build();
    }

    static SharedFolderOperationProto setMember(ProfileId profile, SharedFolderRole role) {
        return SharedFolderOperationProto.newBuilder().setMemberSet(SharedFolderMemberSetOperationProto.newBuilder()
                .setProfileId(profile.toProto()).setRole(role.toProto())).build();
    }

    static SharedFolderOperationProto removeMember(ProfileId profile) {
        return SharedFolderOperationProto.newBuilder()
                .setMemberRemove(SharedFolderMemberRemoveOperationProto.newBuilder().setProfileId(profile.toProto()))
                .build();
    }

    static SharedFolderOperationProto delete(FullGuid id, long timeNanos) {
        return SharedFolderOperationProto.newBuilder()
                .setDelete(FileDeleteOperationProto.newBuilder().setId(id.toProto()).setTimeNanos(timeNanos)).build();
    }

    /**
     * The data parts of an operation. Also checks that they match the rest of the
     * operation, so this does not have to be considered when applying it.
     *
     * @throws IllegalArgumentException if they are not valid
     */
    static List<DataPart> dataParts(SharedFolderOperationProto operation) {
        return switch (operation.getOperationCase()) {
            case CREATE -> dataParts(operation.getCreate());
            case WRITE -> dataParts(operation.getWrite());
            default -> List.of();
        };
    }

    private static List<DataPart> dataParts(FileCreateOperationProto create) {
        if (!create.hasContent())
            return List.of();
        if (create.getDirectory())
            throw new IllegalArgumentException("A directory cannot have content");
        return List.of(DataPart.fromProto(create.getContent()));
    }

    private static List<DataPart> dataParts(FileWriteOperationProto write) {
        if (write.hasTruncateTo() && (write.getTruncateTo() < 0 || write.getTruncateTo() > FileTree.MAX_FILE_SIZE))
            throw new IllegalArgumentException("Invalid size");
        if (write.getRangesCount() > MAX_RANGES)
            throw new IllegalArgumentException("Too many ranges");
        long total = 0;
        for (var range : write.getRangesList()) {
            if (range.getOffset() < 0 || range.getLength() <= 0
                    || range.getLength() > FileTree.MAX_FILE_SIZE - range.getOffset())
                throw new IllegalArgumentException("Invalid range");
            total = Math.addExact(total, range.getLength());
        }
        if (!write.hasData()) {
            if (total != 0)
                throw new IllegalArgumentException("The data is missing");
            return List.of();
        }
        var data = DataPart.fromProto(write.getData());
        if (data.length() != total || total == 0)
            throw new IllegalArgumentException("The ranges do not match the data");
        return List.of(data);
    }
}
