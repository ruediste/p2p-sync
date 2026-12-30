package com.github.ruediste.p2psync.adddevice;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.HexFormat;
import java.util.List;
import java.util.stream.Stream;

import org.bouncycastle.crypto.CryptoException;
import org.bouncycastle.crypto.agreement.jpake.JPAKEParticipant;
import org.bouncycastle.crypto.agreement.jpake.JPAKEPrimeOrderGroups;
import org.bouncycastle.crypto.agreement.jpake.JPAKERound1Payload;
import org.bouncycastle.crypto.agreement.jpake.JPAKERound2Payload;
import org.bouncycastle.crypto.agreement.jpake.JPAKERound3Payload;
import org.bouncycastle.crypto.digests.SHA256Digest;

import com.github.ruediste.p2psync.libp2p.core.PeerId;
import com.github.ruediste.p2psync.proto.AddDevice.PinRound1Proto;
import com.github.ruediste.p2psync.proto.AddDevice.PinRound2Proto;
import com.google.protobuf.ByteString;

/**
 * Finds out whether both devices know the same PIN, for a single entry of it. Uses
 * the key exchange J-PAKE (RFC 8236), so nothing is sent from which the PIN could be
 * guessed.
 *
 * <p>
 * The methods have to be called in the order of declaration. The PIN is bound to
 * the connection: if a device in between forwards everything, the exchange fails.
 */
final class PinExchange {
    static final int PIN_DIGITS = 6;
    private static final String DOMAIN = "p2p-sync:add-device:v1";
    /** The size of the group. */
    private static final int MAX_NUMBER_BYTES = 384;
    private static final SecureRandom RANDOM = new SecureRandom();

    enum Role {
        NEW_DEVICE, EXISTING_DEVICE;

        Role other() {
            return this == NEW_DEVICE ? EXISTING_DEVICE : NEW_DEVICE;
        }
    }

    /** What the other device has sent does not follow the protocol. */
    static final class InvalidExchangeException extends Exception {
        private static final long serialVersionUID = 1L;

        InvalidExchangeException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    private final JPAKEParticipant participant;
    private final String selfId;
    private final String otherId;
    private BigInteger key;

    /**
     * @param channelBinding of the connection, see {@code RemotePeer.channelBinding}
     */
    PinExchange(Role role, String pin, byte[] channelBinding, PeerId self, PeerId other) {
        if (!isValid(pin))
            throw new IllegalArgumentException("Not a PIN");
        selfId = role + ":" + self.toBase58();
        otherId = role.other() + ":" + other.toBase58();
        participant = new JPAKEParticipant(selfId, password(pin, channelBinding), JPAKEPrimeOrderGroups.NIST_3072,
                new SHA256Digest(), RANDOM);
    }

    static String newPin() {
        return String.format("%0" + PIN_DIGITS + "d", RANDOM.nextInt(1_000_000));
    }

    static boolean isValid(String pin) {
        return pin.length() == PIN_DIGITS && pin.chars().allMatch(c -> c >= '0' && c <= '9');
    }

    /** The other parts have a fixed length, or follow at the end. */
    private static char[] password(String pin, byte[] channelBinding) {
        var digest = new SHA256Digest();
        for (byte[] part : List.of(DOMAIN.getBytes(StandardCharsets.UTF_8), pin.getBytes(StandardCharsets.UTF_8),
                channelBinding))
            digest.update(part, 0, part.length);
        byte[] hash = new byte[digest.getDigestSize()];
        digest.doFinal(hash, 0);
        return HexFormat.of().formatHex(hash).toCharArray();
    }

    PinRound1Proto createRound1() {
        var payload = participant.createRound1PayloadToSend();
        return PinRound1Proto.newBuilder().setGx1(toBytes(payload.getGx1())).setGx2(toBytes(payload.getGx2()))
                .addAllProofX1(toBytes(payload.getKnowledgeProofForX1()))
                .addAllProofX2(toBytes(payload.getKnowledgeProofForX2())).build();
    }

    /** Has to be called after {@link #createRound1}. */
    PinRound2Proto createRound2(PinRound1Proto received) throws InvalidExchangeException {
        try {
            participant.validateRound1PayloadReceived(new JPAKERound1Payload(otherId, toNumber(received.getGx1()),
                    toNumber(received.getGx2()), toNumbers(received.getProofX1List()),
                    toNumbers(received.getProofX2List())));
        } catch (CryptoException | RuntimeException e) {
            throw new InvalidExchangeException("Invalid first round", e);
        }
        var payload = participant.createRound2PayloadToSend();
        return PinRound2Proto.newBuilder().setA(toBytes(payload.getA()))
                .addAllProofX2S(toBytes(payload.getKnowledgeProofForX2s())).build();
    }

    /** Proves to the other device that this one knows the PIN. */
    ByteString createConfirmation(PinRound2Proto received) throws InvalidExchangeException {
        try {
            participant.validateRound2PayloadReceived(new JPAKERound2Payload(otherId, toNumber(received.getA()),
                    toNumbers(received.getProofX2SList())));
        } catch (CryptoException | RuntimeException e) {
            throw new InvalidExchangeException("Invalid second round", e);
        }
        key = participant.calculateKeyingMaterial();
        return toBytes(participant.createRound3PayloadToSend(key).getMacTag());
    }

    /** Whether the other device knows the same PIN. */
    boolean isConfirmedBy(ByteString confirmation) {
        try {
            participant.validateRound3PayloadReceived(new JPAKERound3Payload(otherId, toSignedNumber(confirmation)), key);
            return true;
        } catch (CryptoException | IllegalArgumentException e) {
            return false;
        }
    }

    /** The confirmation can be negative, unlike the other numbers. */
    private static BigInteger toSignedNumber(ByteString number) {
        if (number.isEmpty() || number.size() > MAX_NUMBER_BYTES)
            throw new IllegalArgumentException("Invalid confirmation");
        return new BigInteger(number.toByteArray());
    }

    private static List<ByteString> toBytes(BigInteger[] numbers) {
        return Stream.of(numbers).map(PinExchange::toBytes).toList();
    }

    private static ByteString toBytes(BigInteger number) {
        return ByteString.copyFrom(number.toByteArray());
    }

    private static BigInteger[] toNumbers(List<ByteString> numbers) {
        // the implementation only expects two
        if (numbers.size() != 2)
            throw new IllegalArgumentException("Malformed proof");
        return numbers.stream().map(PinExchange::toNumber).toArray(BigInteger[]::new);
    }

    /** Calculating with larger numbers would take a long time. */
    private static BigInteger toNumber(ByteString number) {
        // there can be an additional byte for the sign
        if (number.size() > MAX_NUMBER_BYTES + 1)
            throw new IllegalArgumentException("The number is too large");
        return new BigInteger(1, number.toByteArray());
    }
}
