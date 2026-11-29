package com.github.ruediste.p2psync.syncunit.todolist;

import java.util.Collections;
import java.util.Map;
import java.util.TreeMap;

import com.github.ruediste.p2psync.identity.UserId;
import com.github.ruediste.p2psync.syncunit.OperationId;
import com.github.ruediste.p2psync.syncunit.OperationIndex;
import com.github.ruediste.p2psync.syncunit.SyncUnit;
import com.github.ruediste.p2psync.syncunit.SyncUnitAuthorization;
import com.github.ruediste.p2psync.syncunit.SyncUnitContentOperation;
import com.github.ruediste.p2psync.syncunit.SyncUnitHost;
import com.github.ruediste.p2psync.syncunit.SyncUnitId;
import com.github.ruediste.p2psync.syncunit.SyncUnitOperation;
import com.github.ruediste.p2psync.syncunit.UnitRootStore;

/**
 * A set of items identified by a key, each holding an arbitrary byte payload. An
 * item is defined by the last operation that set it. The items are never held in
 * memory: the unit keeps an {@link OperationIndex} from item key to the defining
 * operation in the node data file, and reads the payload from the operation.
 */
public final class TodoListUnit extends SyncUnit {
    /** Item key to the operation that defines the item. */
    private OperationIndex contentIndex;

    public TodoListUnit(SyncUnitHost host, SyncUnitId id, UserId creator) {
        super(host, id, SyncUnitAuthorization.Type.TODO_LIST, creator);
        contentIndex = new OperationIndex(host.dataStorage());
    }

    @Override
    protected SyncUnit newInstance(SyncUnitHost target) {
        return new TodoListUnit(target, id, creator);
    }

    @Override
    protected SyncUnitAuthorization.Action contentAction(SyncUnitContentOperation.Kind kind) {
        return switch (kind) {
            case TODO_SET, TODO_DELETE -> SyncUnitAuthorization.Action.MODIFY;
            default -> null;
        };
    }

    @Override
    protected ContentReplay startContentReplay() {
        var rebuilt = new OperationIndex(host.dataStorage());
        return new ContentReplay() {
            @Override
            public void accept(OperationId operationId, SyncUnitContentOperation content) {
                switch (content.kind()) {
                    case TODO_SET -> rebuilt.put(content.key(), operationId);
                    case TODO_DELETE -> rebuilt.remove(content.key());
                    default -> {
                    }
                }
            }

            @Override
            public void commit() {
                contentIndex = rebuilt;
            }
        };
    }

    @Override
    public void registerRoots() {
        super.registerRoots();
        host.unitRoots().put(id, UnitRootStore.CONTENT_INDEX, contentIndex.rootOffset());
    }

    @Override
    public void dispose() {
        super.dispose();
        host.unitRoots().put(id, UnitRootStore.CONTENT_INDEX, 0);
    }

    public void putItem(UserId authorId, String itemId, byte[] content) {
        recordContent(authorId, SyncUnitContentOperation.Kind.TODO_SET, validateKey(itemId), content);
    }

    public void deleteItem(UserId authorId, String itemId) {
        recordContent(authorId, SyncUnitContentOperation.Kind.TODO_DELETE, validateKey(itemId), new byte[0]);
    }

    /** The content of an item, or null if there is no such item. */
    public byte[] readItem(UserId readerId, String itemId) {
        synchronized (host.lock()) {
            requireAccess(readerId, SyncUnitAuthorization.Action.VIEW);
            var operationId = contentIndex.get(validateKey(itemId));
            if (operationId == null)
                return null;
            return definingContent(operationId).payload();
        }
    }

    /** All items by key. The caller asked for all of them, so they are read into the result. */
    public Map<String, byte[]> listItems(UserId readerId) {
        synchronized (host.lock()) {
            requireAccess(readerId, SyncUnitAuthorization.Action.VIEW);
            var result = new TreeMap<String, byte[]>();
            for (var operationId : contentIndex.ids()) {
                var content = definingContent(operationId);
                result.put(content.key(), content.payload());
            }
            return Collections.unmodifiableMap(result);
        }
    }

    private SyncUnitContentOperation definingContent(OperationId operationId) {
        var operation = operation(operationId);
        if (!(operation instanceof SyncUnitOperation.ContentOperation contentOperation))
            throw new IllegalStateException("The content index refers to a missing operation");
        return contentOperation.payload();
    }
}
