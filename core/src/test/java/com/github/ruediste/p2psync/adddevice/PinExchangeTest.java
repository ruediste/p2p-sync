package com.github.ruediste.p2psync.adddevice;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.IntStream;

import org.bouncycastle.crypto.agreement.jpake.JPAKEPrimeOrderGroups;
import org.junit.jupiter.api.Test;

import com.github.ruediste.p2psync.adddevice.PinExchange.InvalidExchangeException;
import com.github.ruediste.p2psync.adddevice.PinExchange.Role;
import com.github.ruediste.p2psync.libp2p.core.PeerId;
import com.google.protobuf.ByteString;
import com.google.protobuf.MessageLite;

class PinExchangeTest {
    private static final byte[] CONNECTION = { 1, 2, 3 };
    private final PeerId newDevice = PeerId.random();
    private final PeerId existingDevice = PeerId.random();

    private PinExchange newDevice(String pin, byte[] connection) {
        return new PinExchange(Role.NEW_DEVICE, pin, connection, newDevice, existingDevice);
    }

    private PinExchange existingDevice(String pin, byte[] connection) {
        return new PinExchange(Role.EXISTING_DEVICE, pin, connection, existingDevice, newDevice);
    }

    /**
     * Runs the exchange. Adds everything sent to the list, if there is one.
     *
     * @return whether the first and the second device have confirmed the PIN
     */
    private static List<Boolean> run(PinExchange a, PinExchange b, List<MessageLite> sent)
            throws InvalidExchangeException {
        var a1 = a.createRound1();
        var b1 = b.createRound1();
        var a2 = a.createRound2(b1);
        var b2 = b.createRound2(a1);
        var aConfirmation = a.createConfirmation(b2);
        var bConfirmation = b.createConfirmation(a2);
        if (sent != null)
            sent.addAll(List.of(a1, b1, a2, b2));
        return List.of(b.isConfirmedBy(aConfirmation), a.isConfirmedBy(bConfirmation));
    }

    /**
     * Runs the exchange with the same and with different PINs. Verifies that both
     * devices find out whether they are the same. Repeated, as the values are random,
     * and their encoding depends on the first bit.
     */
    @Test
    void onlySamePinIsConfirmed() throws Exception {
        for (int i = 0; i < 10; i++)
            assertEquals(List.of(true, true), run(newDevice("012345", CONNECTION),
                    existingDevice("012345", CONNECTION), null));
        assertEquals(List.of(false, false), run(newDevice("012345", CONNECTION),
                existingDevice("012346", CONNECTION), null));
    }

    /**
     * Uses the right PIN on two different connections, as if a device in between
     * forwarded everything. Also lets the devices see another peer than the one
     * they are connected to, and both use the same role. Verifies that the PIN is not
     * confirmed.
     */
    @Test
    void exchangeIsBoundToTheConnection() throws Exception {
        assertEquals(List.of(false, false), run(newDevice("012345", CONNECTION),
                existingDevice("012345", new byte[] { 1, 2, 4 }), null));

        var attacker = PeerId.random();
        assertThrows(InvalidExchangeException.class, () -> run(newDevice("012345", CONNECTION),
                new PinExchange(Role.EXISTING_DEVICE, "012345", CONNECTION, attacker, newDevice), null));
        assertThrows(InvalidExchangeException.class, () -> run(newDevice("012345", CONNECTION),
                new PinExchange(Role.NEW_DEVICE, "012345", CONNECTION, existingDevice, newDevice), null));
    }

    /**
     * Sends the messages of a device back to it. Verifies that they are rejected, so
     * nobody can pretend to know the PIN this way.
     */
    @Test
    void reflectedMessagesAreRejected() {
        var exchange = newDevice("012345", CONNECTION);
        var round1 = exchange.createRound1();
        assertThrows(InvalidExchangeException.class, () -> exchange.createRound2(round1));
    }

    /**
     * Replaces a value of the first round by the neutral element, by zero, by an element
     * outside of the subgroup, and by one which is too large, and removes a part of
     * a proof. Verifies that each is rejected, as the key could be known or the
     * calculation could take too long otherwise.
     */
    @Test
    void invalidValuesAreRejected() {
        BigInteger p = JPAKEPrimeOrderGroups.NIST_3072.getP();
        var invalid = new ArrayList<ByteString>();
        for (BigInteger value : List.of(BigInteger.ONE, BigInteger.ZERO, p.subtract(BigInteger.ONE), p))
            invalid.add(ByteString.copyFrom(value.toByteArray()));
        invalid.add(ByteString.copyFrom(new byte[100_000]));
        for (ByteString value : invalid) {
            var exchange = newDevice("012345", CONNECTION);
            exchange.createRound1();
            var round1 = existingDevice("012345", CONNECTION).createRound1().toBuilder().setGx2(value).build();
            assertThrows(InvalidExchangeException.class, () -> exchange.createRound2(round1));
        }
        var exchange = newDevice("012345", CONNECTION);
        exchange.createRound1();
        var round1 = existingDevice("012345", CONNECTION).createRound1();
        var shortened = round1.toBuilder().clearProofX1().addProofX1(round1.getProofX1(0)).build();
        assertThrows(InvalidExchangeException.class, () -> exchange.createRound2(shortened));
    }

    /**
     * Runs the exchange twice with the same PIN. Verifies that everything sent differs,
     * so it does not depend on the PIN in a recognizable way.
     */
    @Test
    void messagesDifferEachTime() throws Exception {
        var first = new ArrayList<MessageLite>();
        var second = new ArrayList<MessageLite>();
        run(newDevice("012345", CONNECTION), existingDevice("012345", CONNECTION), first);
        run(newDevice("012345", CONNECTION), existingDevice("012345", CONNECTION), second);
        assertEquals(4, first.size());
        for (int i = 0; i < first.size(); i++)
            assertNotEquals(first.get(i), second.get(i));
    }

    /** Verifies the format of new PINs, and that they differ. */
    @Test
    void pinsAreRandom() {
        var pins = IntStream.range(0, 1000).mapToObj(i -> PinExchange.newPin()).toList();
        assertTrue(pins.stream().allMatch(PinExchange::isValid));
        assertTrue(pins.stream().distinct().count() > 950);
        assertFalse(PinExchange.isValid("12345"));
        assertFalse(PinExchange.isValid("12345a"));
        assertFalse(PinExchange.isValid("\u0661\u0662\u0663\u0664\u0665\u0666"));
    }
}
