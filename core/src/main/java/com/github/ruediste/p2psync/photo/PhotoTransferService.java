package com.github.ruediste.p2psync.photo;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Function;

import com.github.ruediste.p2psync.device.Device;
import com.github.ruediste.p2psync.identity.FullGuid;
import com.github.ruediste.p2psync.identity.ProfileId;
import com.github.ruediste.p2psync.libp2p.core.Connection;
import com.github.ruediste.p2psync.photo.PhotoContentService.Missing;
import com.github.ruediste.p2psync.photo.PhotoContentService.Writer;
import com.github.ruediste.p2psync.photo.PhotoContentStore.Kind;
import com.github.ruediste.p2psync.proto.Photo.PhotoContentItemProto;
import com.github.ruediste.p2psync.proto.Photo.PhotoContentRequestProto;
import com.github.ruediste.p2psync.proto.Photo.PhotoContentResponseProto;
import com.github.ruediste.p2psync.proto.Photo.PhotoContentStartProto;
import com.github.ruediste.p2psync.proto.Photo.PhotoContentStatusProto;
import com.github.ruediste.p2psync.sync.DataPart;
import com.github.ruediste.p2psync.sync.UnitTransferProtocol.ResponseReader;
import com.google.protobuf.ByteString;

/**
 * Retrieves full files and display previews from other devices, and answers their
 * requests. See {@code doc/photos.md}.
 */
public final class PhotoTransferService {
    static final int MAX_ITEMS = 500;
    private static final int CHUNK_BYTES = 64 * 1024;
    static final int MAX_PREVIEW_BYTES = 2_000_000;
    /** The others are told about full files after this time or number. */
    private static final long HOLD_INTERVAL_NANOS = 60_000_000_000L;
    private static final long HOLD_BYTES = 50_000_000;

    /** The other device does not follow the protocol, or its content is damaged. */
    static final class InvalidContentException extends RuntimeException {
        private static final long serialVersionUID = 1L;

        InvalidContentException(String message) {
            super(message);
        }
    }

    private final Device device;
    private final PhotoContentService contents;

    public PhotoTransferService(Device device) {
        this.device = device;
        contents = device.photoContents;
    }

    // ------------------------------------------------------------------
    // Responding device
    // ------------------------------------------------------------------

    void respond(PhotoContentRequestProto request, Function<Set<ProfileId>, Set<ProfileId>> provenProfiles,
            Consumer<PhotoContentResponseProto> sender) {
        if (request.getItemsCount() > MAX_ITEMS)
            throw new IllegalArgumentException("Too many items");
        var unit = findUnit(FullGuid.fromProto(request.getUnitId()));
        // does not tell others whether this device has the library
        if (unit == null || provenProfiles.apply(device.read(unit::accessProfiles)).isEmpty()) {
            request.getItemsList().forEach(item -> sender.accept(notAvailable()));
            return;
        }
        boolean notNow = false;
        for (var item : request.getItemsList()) {
            var fullHash = PhotoHash.fromProto(item.getFullHash());
            var kind = Kind.fromProto(item.getKind());
            notNow |= kind == Kind.FULL && contents.windowLimit.isReached();
            if (notNow) {
                sender.accept(status(PhotoContentStatusProto.PHOTO_CONTENT_NOT_NOW));
                continue;
            }
            switch (kind) {
                case FULL -> sendFullFile(unit, fullHash, item.getOffset(), sender);
                case DISPLAY -> sendPreview(unit, fullHash, sender);
            }
        }
    }

    /** {@code null} if this device cannot supply anything. */
    private PhotoSyncUnit findUnit(FullGuid id) {
        return device.read(() -> device.findAnyUnit(id) instanceof PhotoSyncUnit unit && unit.canRecord() ? unit
                : null);
    }

    private static PhotoContentResponseProto notAvailable() {
        return status(PhotoContentStatusProto.PHOTO_CONTENT_NOT_AVAILABLE);
    }

    private static PhotoContentResponseProto status(PhotoContentStatusProto status) {
        return PhotoContentResponseProto.newBuilder().setStart(PhotoContentStartProto.newBuilder().setStatus(status))
                .build();
    }

    private static PhotoContentResponseProto available(long size, long offset) {
        return PhotoContentResponseProto.newBuilder().setStart(PhotoContentStartProto.newBuilder()
                .setStatus(PhotoContentStatusProto.PHOTO_CONTENT_AVAILABLE).setSize(size).setOffset(offset)).build();
    }

    private static PhotoContentResponseProto chunk(byte[] data, int offset, int length) {
        return PhotoContentResponseProto.newBuilder().setChunk(ByteString.copyFrom(data, offset, length)).build();
    }

    private void sendFullFile(PhotoSyncUnit unit, PhotoHash fullHash, long offset,
            Consumer<PhotoContentResponseProto> sender) {
        var data = device.read(() -> unit.photos.isUsed(fullHash)) ? contents.fullFile(fullHash) : null;
        if (data == null || offset < 0 || offset > data.size()) {
            sender.accept(notAvailable());
            return;
        }
        sender.accept(available(data.size(), offset));
        var digest = DataPart.newDigest();
        for (long position = offset; position < data.size();) {
            byte[] chunk = data.read(position, CHUNK_BYTES);
            if (chunk.length == 0)
                throw new IllegalStateException("The content is not complete");
            digest.update(chunk);
            sender.accept(chunk(chunk, 0, chunk.length));
            position += chunk.length;
            contents.windowLimit.add(chunk.length);
            // the other device continues there the next time
            if (position < data.size() && contents.windowLimit.isReached())
                throw new IllegalStateException("The limit of the sync window has been reached");
        }
        // the other device notices it too
        if (offset == 0 && !PhotoHash.fromBytes(digest.digest()).equals(fullHash))
            contents.removeDamaged(fullHash);
    }

    private void sendPreview(PhotoSyncUnit unit, PhotoHash fullHash, Consumer<PhotoContentResponseProto> sender) {
        var format = device.read(() -> unit.photos.entriesOf(fullHash).stream().map(PhotoEntry::of)
                .filter(entry -> entry.fullHash().equals(fullHash)).findFirst().map(PhotoEntry::format).orElse(null));
        byte[] preview = format == null ? null : contents.displayPreview(format, fullHash, null);
        if (preview == null || preview.length > MAX_PREVIEW_BYTES) {
            sender.accept(notAvailable());
            return;
        }
        sender.accept(available(preview.length, 0));
        for (int offset = 0; offset < preview.length; offset += CHUNK_BYTES)
            sender.accept(chunk(preview, offset, Math.min(CHUNK_BYTES, preview.length - offset)));
    }

    // ------------------------------------------------------------------
    // Requesting device
    // ------------------------------------------------------------------

    /** The state of a transfer, decides whether to continue. */
    public interface TransferObserver {
        boolean isStopped();

        /** @param bytes received since the last call */
        void received(long bytes);
    }

    /**
     * Retrieves full files, and records that this device stores them. What has been received
     * when the transfer is interrupted is kept, and continued by the next one.
     *
     * @param items up to {@link #MAX_ITEMS}
     * @return those the other device has not sent
     * @throws InvalidContentException if the other device should not be used for some
     *                                 time
     */
    List<Missing> retrieve(Connection connection, PhotoContentProtocol protocol, PhotoSyncUnit unit,
            List<Missing> items, TransferObserver observer) {
        var request = PhotoContentRequestProto.newBuilder().setUnitId(unit.id.toProto());
        for (var item : items)
            request.addItems(PhotoContentItemProto.newBuilder().setFullHash(item.fullHash().toProto())
                    .setKind(Kind.FULL.toProto()).setOffset(contents.retrievedBytes(unit, item.fullHash())));
        return protocol.request(connection, device.read(unit::accessProfiles), request.build(), responses -> {
            var result = new ArrayList<Missing>();
            var completed = new ArrayList<PhotoHash>();
            long completedBytes = 0;
            long lastRecorded = System.nanoTime();
            try {
                for (int i = 0; i < items.size(); i++) {
                    var item = items.get(i);
                    if (observer.isStopped()) {
                        result.addAll(items.subList(i, items.size()));
                        break;
                    }
                    if (receive(responses, unit, item, request.getItems(i).getOffset(), observer)) {
                        completed.add(item.fullHash());
                        completedBytes += item.size();
                    } else
                        result.add(item);
                    if (completed.size() >= MAX_ITEMS || completedBytes >= HOLD_BYTES
                            || System.nanoTime() - lastRecorded > HOLD_INTERVAL_NANOS) {
                        contents.recordHoldings(unit, completed);
                        completed.clear();
                        completedBytes = 0;
                        lastRecorded = System.nanoTime();
                    }
                }
            } finally {
                contents.recordHoldings(unit, completed);
            }
            return result;
        });
    }

    private static PhotoContentStartProto start(PhotoContentResponseProto response) {
        if (!response.hasStart())
            throw new InvalidContentException("The start is missing");
        return response.getStart();
    }

    private static byte[] chunk(PhotoContentResponseProto response, long remaining) {
        byte[] data = response.getChunk().toByteArray();
        if (!response.hasChunk() || data.length == 0 || data.length > remaining)
            throw new InvalidContentException("Unexpected response");
        return data;
    }

    /** Returns whether the full file has been received. */
    private boolean receive(ResponseReader<PhotoContentResponseProto> responses, PhotoSyncUnit unit, Missing item,
            long offset, TransferObserver observer) {
        var start = start(responses.next());
        if (start.getStatus() != PhotoContentStatusProto.PHOTO_CONTENT_AVAILABLE)
            return false;
        if (start.getOffset() != offset || start.getSize() < offset)
            throw new InvalidContentException("Unexpected position");
        // The size in the entry can be wrong, but the one of the content is verified by the
        // hash. Must not fill the disk
        if (start.getSize() != item.size())
            throw new InvalidContentException("Unexpected size");
        var writer = contents.startRetrieval(unit, item.fullHash(), item.size(), responses::keepAlive);
        if (writer.size() != offset) {
            writer.discard();
            throw new IllegalStateException("The content has been changed by another transfer");
        }
        receive(responses, writer, start.getSize() - offset, observer);
        if (!contents.completeRetrieval(unit, item.fullHash(), writer))
            throw new InvalidContentException("The content does not have the expected hash");
        return true;
    }

    /** Writes everything received, also if the transfer fails. */
    private static void receive(ResponseReader<PhotoContentResponseProto> responses, Writer writer, long size,
            TransferObserver observer) {
        var buffer = new ByteArrayOutputStream();
        for (long remaining = size; remaining > 0;) {
            byte[] data;
            try {
                data = chunk(responses.next(), remaining);
            } catch (RuntimeException e) {
                // continued by the next transfer
                write(writer, buffer, observer);
                throw e;
            }
            buffer.writeBytes(data);
            remaining -= data.length;
            if (buffer.size() >= PhotoContentStore.MAX_WRITE_BYTES - CHUNK_BYTES || remaining == 0) {
                write(writer, buffer, observer);
                if (observer.isStopped())
                    throw new IllegalStateException("The transfer has been stopped");
            }
        }
    }

    /**
     * Retrieves a full file this device does not have to store, for viewing or exporting it.
     *
     * @return the file, which the caller has to complete or discard. {@code null} if the
     *         other device does not have it
     */
    Writer retrieveForViewing(Connection connection, PhotoContentProtocol protocol, PhotoSyncUnit unit,
            PhotoHash fullHash, long size, TransferObserver observer) {
        var request = PhotoContentRequestProto.newBuilder().setUnitId(unit.id.toProto())
                .addItems(PhotoContentItemProto.newBuilder().setFullHash(fullHash.toProto())
                        .setKind(Kind.FULL.toProto()))
                .build();
        return protocol.request(connection, device.read(unit::accessProfiles), request, responses -> {
            var start = start(responses.next());
            if (start.getStatus() != PhotoContentStatusProto.PHOTO_CONTENT_AVAILABLE)
                return null;
            if (start.getOffset() != 0 || start.getSize() != size)
                throw new InvalidContentException("Unexpected size");
            var writer = contents.startImport(unit, size);
            boolean valid = false;
            try {
                receive(responses, writer, size, observer);
                valid = writer.hash().equals(fullHash);
            } finally {
                if (!valid)
                    writer.discard();
            }
            if (!valid)
                throw new InvalidContentException("The content does not have the expected hash");
            return writer;
        });
    }

    private static void write(Writer writer, ByteArrayOutputStream buffer, TransferObserver observer) {
        if (buffer.size() == 0)
            return;
        writer.write(buffer.toByteArray());
        observer.received(buffer.size());
        buffer.reset();
    }

    /**
     * Retrieves the display preview of a photo and adds it to the cache.
     *
     * @return the JPEG file, {@code null} if the other device does not have it
     */
    byte[] retrievePreview(Connection connection, PhotoContentProtocol protocol, PhotoSyncUnit unit,
            PhotoHash fullHash) {
        var request = PhotoContentRequestProto.newBuilder().setUnitId(unit.id.toProto())
                .addItems(PhotoContentItemProto.newBuilder().setFullHash(fullHash.toProto())
                        .setKind(Kind.DISPLAY.toProto()))
                .build();
        byte[] preview = protocol.request(connection, device.read(unit::accessProfiles), request,
                PhotoTransferService::receivePreview);
        if (preview != null)
            contents.addDisplayPreview(fullHash, preview);
        return preview;
    }

    /** {@code null} if the other device cannot supply it. */
    private static byte[] receivePreview(ResponseReader<PhotoContentResponseProto> responses) {
        var start = start(responses.next());
        if (start.getStatus() != PhotoContentStatusProto.PHOTO_CONTENT_AVAILABLE)
            return null;
        if (start.getSize() <= 0 || start.getSize() > MAX_PREVIEW_BYTES)
            throw new InvalidContentException("Invalid size of a preview");
        var buffer = new ByteArrayOutputStream();
        while (buffer.size() < start.getSize())
            buffer.writeBytes(chunk(responses.next(), start.getSize() - buffer.size()));
        byte[] preview = buffer.toByteArray();
        if (!PhotoFormats.isJpegWithin(preview, PhotoSource.DISPLAY_PIXELS))
            throw new InvalidContentException("Not a valid preview");
        return preview;
    }

    /**
     * Retrieves display previews in advance, and holds them.
     *
     * @param fullHashes up to {@link #MAX_ITEMS}
     * @return those the other device cannot supply
     */
    List<PhotoHash> retrievePreviewsInAdvance(Connection connection, PhotoContentProtocol protocol,
            PhotoSyncUnit unit, List<PhotoHash> fullHashes, TransferObserver observer) {
        var request = PhotoContentRequestProto.newBuilder().setUnitId(unit.id.toProto());
        for (var fullHash : fullHashes)
            request.addItems(PhotoContentItemProto.newBuilder().setFullHash(fullHash.toProto())
                    .setKind(Kind.DISPLAY.toProto()));
        return protocol.request(connection, device.read(unit::accessProfiles), request.build(), responses -> {
            var result = new ArrayList<PhotoHash>();
            for (var fullHash : fullHashes) {
                // requested again later
                if (observer.isStopped() || !contents.hasSpaceFor(MAX_PREVIEW_BYTES))
                    break;
                byte[] preview = receivePreview(responses);
                if (preview == null)
                    result.add(fullHash);
                else {
                    observer.received(preview.length);
                    contents.addPreviewInAdvance(unit, fullHash, preview);
                }
            }
            return result;
        });
    }
}
