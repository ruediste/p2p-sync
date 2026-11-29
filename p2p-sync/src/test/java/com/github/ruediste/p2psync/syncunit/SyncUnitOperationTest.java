package com.github.ruediste.p2psync.syncunit;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import com.github.ruediste.p2psync.identity.NodeId;
import com.github.ruediste.p2psync.identity.UserId;
import com.github.ruediste.p2psync.libp2p.crypto.PrivKey;
import com.github.ruediste.p2psync.libp2p.crypto.keys.Ed25519PrivateKey;

class SyncUnitOperationTest {
    /**
     * Verifies both operation variants retain their protobuf bytes, IDs and
     * signatures through parsing, and that equality distinguishes conflicting
     * content and operation kinds.
     */
    @Test
    void variantsRoundTripAndCompareBySerializedPayload() {
        PrivKey key = Ed25519PrivateKey.generateKeyPair();
        var author = UserId.fromPublicKey(key.publicKey());
        var unitId = SyncUnitId.create();
        var nodeId = NodeId.fromBytes(new byte[32]);
        var authorization = SyncUnitAuthorization.Operation.sign(unitId, 3, nodeId, key,
                SyncUnitAuthorization.Action.INVITE, author, SyncUnitAuthorization.Role.EDITOR);
        var content = SyncUnitContentOperation.sign(unitId, 3, nodeId, key,
                SyncUnitContentOperation.Kind.TODO_SET, "item", new byte[] { 1, 2, 3 });

        var authorizationOperation = SyncUnitOperation.authorization(authorization);
        var contentOperation = SyncUnitOperation.content(content);
        var parsedAuthorization = SyncUnitOperation.parse(authorizationOperation.toStoredOperation().payload);
        var parsedContent = SyncUnitOperation.parse(contentOperation.toStoredOperation().payload);

        assertInstanceOf(SyncUnitOperation.AuthorizationOperation.class, parsedAuthorization);
        assertInstanceOf(SyncUnitOperation.ContentOperation.class, parsedContent);
        assertEquals(authorizationOperation.id(), parsedAuthorization.id());
        assertEquals(contentOperation.id(), parsedContent.id());
        assertEquals("a:", authorizationOperation.clockPrefix());
        assertEquals("c:", contentOperation.clockPrefix());
        assertArrayEquals(authorization.signature(), authorizationOperation.signature());
        assertArrayEquals(content.signature(), contentOperation.signature());
        assertArrayEquals(authorizationOperation.toStoredOperation().payload,
                parsedAuthorization.toStoredOperation().payload);
        assertArrayEquals(contentOperation.toStoredOperation().payload,
                parsedContent.toStoredOperation().payload);
        assertTrue(SyncUnitOperation.same(authorizationOperation, parsedAuthorization));
        assertTrue(SyncUnitOperation.same(contentOperation, parsedContent));
        assertFalse(SyncUnitOperation.same(authorizationOperation, contentOperation));

        var conflictingContent = SyncUnitOperation.content(SyncUnitContentOperation.sign(unitId, 3, nodeId, key,
                SyncUnitContentOperation.Kind.TODO_SET, "item", new byte[] { 3, 2, 1 }));
        assertEquals(contentOperation.id(), conflictingContent.id());
        assertFalse(SyncUnitOperation.same(contentOperation, conflictingContent));
    }
}
