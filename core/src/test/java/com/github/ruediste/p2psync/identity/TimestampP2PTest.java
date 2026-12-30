package com.github.ruediste.p2psync.identity;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.Arrays;

import org.junit.jupiter.api.Test;

/**
 * Verifies that a {@link TimestampP2P} survives conversion to bytes and back,
 * both directly and through its B-tree key type.
 */
public class TimestampP2PTest {

    @Test
    void roundTrip() {
        byte[] nodeBytes = new byte[ParticipantId.LENGTH];
        Arrays.fill(nodeBytes, (byte) 7);
        nodeBytes[ParticipantId.LENGTH - 1] = 42;
        var timestamp = new TimestampP2P(123456789L, ParticipantId.fromBytes(nodeBytes));

        assertEquals(timestamp, TimestampP2P.fromBytes(timestamp.bytes()));
        assertEquals(timestamp, TimestampP2P.KEY_TYPE.deserialize(TimestampP2P.KEY_TYPE.serialize(timestamp)));
    }
}
