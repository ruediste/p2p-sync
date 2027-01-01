package com.github.ruediste.p2psync.identity;

import java.util.Locale;

import com.google.protobuf.ByteString;

/**
 * The kinds of structures signed using {@link DomainSignatures}. The signature
 * covers the {@link #prefix()}, so it cannot be used for another kind of
 * structure.
 * <p>
 * The prefix is derived from the name of the constant, for example
 * {@code p2p-sync:profile-proof:v1:}. This makes the prefixes unique, and none is
 * a prefix of another one. Renaming a constant invalidates the existing
 * signatures.
 */
public enum SignatureDomain {
    /** Operations of a sync unit */
    OPERATION,
    /** Proofs that a device hosts a profile */
    PROFILE_PROOF,
    /** Direct messages, signed by the sender */
    MESSAGE,
    /** Receipts of direct messages, signed by the recipient */
    MESSAGE_RECEIPT,
    /** Final rejections of direct messages, signed by the recipient */
    MESSAGE_REJECTION;

    private final ByteString prefix = ByteString
            .copyFromUtf8("p2p-sync:" + name().toLowerCase(Locale.ROOT).replace('_', '-') + ":v1:");

    /** The bytes preceding the signed data. */
    ByteString prefix() {
        return prefix;
    }
}
