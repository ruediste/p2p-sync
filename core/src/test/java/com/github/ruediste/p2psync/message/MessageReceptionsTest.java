package com.github.ruediste.p2psync.message;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import com.github.ruediste.p2psync.identity.FullGuid;
import com.github.ruediste.p2psync.identity.ParticipantId;
import com.github.ruediste.p2psync.identity.ProfileId;
import com.github.ruediste.p2psync.libp2p.crypto.KeyType;
import com.github.ruediste.p2psync.libp2p.crypto.PrivKey;

/** Tests {@link MessageReceptions}. */
class MessageReceptionsTest {
    /**
     * Starts receiving the same message twice, and another one in between. Verifies
     * that the second reception is refused until the first one has ended, and that
     * the messages are independent.
     */
    @Test
    void messageIsOnlyReceivedOnceAtATime() {
        var sender = ProfileId.fromPublicKey(PrivKey.generate(KeyType.ED25519).publicKey());
        var device = ParticipantId.fromBytes(new byte[ParticipantId.LENGTH]);
        var first = new MessageKey(sender, new FullGuid(device, 1));
        var second = new MessageKey(sender, new FullGuid(device, 2));
        var receptions = new MessageReceptions();

        assertTrue(receptions.start(first));
        assertTrue(receptions.start(second));
        assertFalse(receptions.start(first));
        receptions.end(first);
        assertTrue(receptions.start(first));
        assertFalse(receptions.start(second));
    }
}
