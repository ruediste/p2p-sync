package com.github.ruediste.p2psync.storage;

import com.google.protobuf.MessageLite;
import com.google.protobuf.Parser;

/**
 * A {@link BlobPartMap} with a protobuf object of a fixed type in part 0. The
 * remaining parts are plain blobs. The part numbers are the same as in
 * {@link BlobPartMap}, thus the first blob is part 1.
 *
 * <p>
 * Part 0 can also be accessed as bytes using the inherited methods, for example
 * to transfer it in chunks.
 *
 * @param <T> type of the object in part 0
 */
public final class TypedBlobPartMap<K, T extends MessageLite> extends BlobPartMap<K> {
    private final Parser<T> parser;

    public TypedBlobPartMap(DataStorage storage, Config<K> config,
            Parser<T> parser) {
        super(storage, config);
        this.parser = parser;
    }

    /** Whether part 0 exists. */
    public boolean containsObject(K key) {
        return contains(key, 0);
    }

    /** Reads part 0. Returns {@code null} if it does not exist. */
    public T readObject(K key) {
        return read(key, 0, parser);
    }

    /** Creates or replaces part 0. The other parts are not changed. */
    public void writeObject(K key, T object) {
        write(key, 0, object);
    }
}
