package com.github.ruediste.p2psync.sync;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Arrays;
import java.util.List;
import java.util.Random;

import org.junit.jupiter.api.Test;

import com.google.protobuf.ByteString;

/** Unit tests for {@link DataPartsVerifier} and {@link DataPart}. */
class DataPartsVerifierTest {
    private static final byte[] FIRST = { 1, 2, 3 };
    private static final byte[] EMPTY = {};
    private static final byte[] LAST = { 4 };

    private final DataPartsVerifier verifier = new DataPartsVerifier(
            List.of(DataPart.of(FIRST), DataPart.of(EMPTY), DataPart.of(LAST)));

    /**
     * Adds three parts, one of them empty, in chunks. Verifies that the parts are
     * only complete once all of their data has arrived.
     */
    @Test
    void validPartsAreAccepted() {
        assertFalse(verifier.isComplete());
        verifier.add(1, new byte[] { 1, 2 });
        assertFalse(verifier.isPartComplete());
        verifier.add(1, new byte[] { 3 });
        assertTrue(verifier.isPartComplete());
        verifier.add(1, EMPTY); // an empty chunk at the end
        verifier.add(2, EMPTY);
        assertFalse(verifier.isComplete());
        verifier.add(3, LAST);
        assertTrue(verifier.isComplete());
        assertTrue(new DataPartsVerifier(List.of()).isComplete());
    }

    /**
     * Verifies that changed, additional and skipped data is rejected, as well as a
     * part which was not announced.
     */
    @Test
    void invalidPartsAreRejected() {
        verifier.add(1, new byte[] { 1, 2 });
        assertThrows(IllegalArgumentException.class, () -> verifier.add(2, EMPTY)); // part 1 is incomplete
        assertThrows(IllegalArgumentException.class, () -> verifier.add(1, new byte[] { 4 })); // changed

        var single = new DataPartsVerifier(List.of(DataPart.of(FIRST)));
        assertThrows(IllegalArgumentException.class, () -> single.add(2, EMPTY)); // skipped
        single.add(1, FIRST);
        assertThrows(IllegalArgumentException.class, () -> single.add(1, LAST)); // too long
        assertThrows(IllegalArgumentException.class, () -> single.add(2, EMPTY)); // not announced
        assertThrows(IllegalArgumentException.class, () -> new DataPartsVerifier(List.of()).add(1, LAST));
    }

    /**
     * Interrupts the transfer of a large part at several positions, including the
     * start and the end. Verifies that it can be completed by reading the first
     * data back, but not if this data has been changed or is missing.
     */
    @Test
    void verificationContinuesAfterInterruption() {
        byte[] data = new byte[2_500_000];
        new Random(1).nextBytes(data);
        var parts = List.of(DataPart.of(FIRST), DataPart.of(data));
        for (int offset : new int[] { 0, 1, 1024 * 1024, 2_000_000, data.length }) {
            var resumed = new DataPartsVerifier(parts);
            resumed.resume(2, offset,
                    (position, length) -> Arrays.copyOfRange(data, (int) position, (int) position + length));
            resumed.add(2, Arrays.copyOfRange(data, offset, data.length));
            assertTrue(resumed.isComplete());
        }

        var changed = new DataPartsVerifier(parts);
        changed.resume(2, 10, (position, length) -> new byte[length]);
        assertThrows(IllegalArgumentException.class,
                () -> changed.add(2, Arrays.copyOfRange(data, 10, data.length)));
        assertThrows(IllegalArgumentException.class,
                () -> new DataPartsVerifier(parts).resume(2, 10, (position, length) -> EMPTY));
    }

    /**
     * Verifies that a description survives the conversion to protobuf, and that one
     * without a hash or with a negative length is rejected.
     */
    @Test
    void descriptionsWithoutHashAreRejected() {
        var part = DataPart.of(FIRST);
        assertEquals(part, DataPart.fromProto(part.toProto()));
        assertEquals(3, part.length());
        assertThrows(IllegalArgumentException.class,
                () -> DataPart.fromProto(part.toProto().toBuilder().clearSha256().build()));
        assertThrows(IllegalArgumentException.class, () -> new DataPart(-1, part.sha256()));
        assertThrows(IllegalArgumentException.class, () -> new DataPart(3, ByteString.copyFrom(new byte[31])));
    }
}
