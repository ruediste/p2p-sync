package com.github.ruediste.p2psync.sync;

import java.util.NoSuchElementException;
import java.util.function.Predicate;
import java.util.function.UnaryOperator;

import com.github.ruediste.p2psync.storage.BTree;
import com.github.ruediste.p2psync.storage.BlobPartMap;
import com.github.ruediste.p2psync.storage.FileTree;

/**
 * Checks each entry of a tree of a snapshot received from another device,
 * including the references to other trees. Works in steps, so the device lock is
 * not held for long.
 *
 * <p>
 * When operations are applied, each one is checked, and the trees are updated
 * together, so they always match. The entries of a snapshot are written
 * directly instead. If they did not match, joining would succeed, but the device
 * would fail later. For example, removing an attachment assumes that its draft
 * exists. Otherwise, applying the operation throws an exception, which blocks
 * the device, and again after each restart. An invalid snapshot can be the result
 * of an error in the program or a damaged database of the other device.
 *
 * <p>
 * There has to be exactly one check for each tree of the state.
 */
public final class StateCheck<K> {
    private final UnaryOperator<K> higherKey;
    private final Predicate<K> isValid;
    private K position;
    private boolean complete;

    /**
     * @param isValid can also throw an exception if an object is malformed or
     *                missing
     */
    public StateCheck(BTree<K, ?> tree, Predicate<K> isValid) {
        this(tree::higherKey, isValid);
    }

    /** See {@link #StateCheck(BTree, Predicate)}. */
    public StateCheck(BlobPartMap<K> map, Predicate<K> isValid) {
        this(map::higherKey, isValid);
    }

    /** Checks the files and directories. */
    public static StateCheck<byte[]> of(FileTree tree, Predicate<byte[]> isValid) {
        return new StateCheck<>(tree::higherKey, key -> tree.isValid(key) && isValid.test(key));
    }

    private StateCheck(UnaryOperator<K> higherKey, Predicate<K> isValid) {
        this.higherKey = higherKey;
        this.isValid = isValid;
    }

    boolean isComplete() {
        return complete;
    }

    /**
     * Checks the next entries.
     *
     * @return false if one of them is not valid
     */
    boolean next(int maxEntries) {
        try {
            for (int i = 0; i < maxEntries; i++) {
                position = higherKey.apply(position);
                if (position == null) {
                    complete = true;
                    return true;
                }
                if (!isValid.test(position))
                    return false;
            }
            return true;
        } catch (IllegalArgumentException | IllegalStateException | NoSuchElementException e) {
            return false;
        }
    }
}
