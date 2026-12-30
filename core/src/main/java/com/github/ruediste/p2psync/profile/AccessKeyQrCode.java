package com.github.ruediste.p2psync.profile;

import java.util.Base64;
import java.util.Optional;

import com.github.ruediste.p2psync.util.QrCodes;

/**
 * Transfers an exported profile to another device by a QR code. Like the exported
 * file, it contains the unencrypted private key. For the code which can be given to
 * others, see {@link com.github.ruediste.p2psync.contact.ContactCode}.
 */
public final class AccessKeyQrCode {
    /** Distinguishes it from other codes. */
    private static final String PREFIX = "p2psync-access-key:";
    /** With more data, the code cannot be scanned reliably from a screen. */
    private static final int MAX_BYTES = 600;

    private AccessKeyQrCode() {
    }

    /**
     * Creates the code, see {@link QrCodes#create}.
     *
     * @param exported see
     *                 {@link com.github.ruediste.p2psync.device.Device#exportAccessKey}
     * @throws IllegalArgumentException if the name of the profile is too long
     */
    public static boolean[][] create(byte[] exported) {
        if (exported.length > MAX_BYTES)
            throw new IllegalArgumentException("The name of the profile is too long for a QR code");
        return QrCodes.create(PREFIX + Base64.getUrlEncoder().withoutPadding().encodeToString(exported));
    }

    /** Whether it is such a code, even if it is damaged. */
    public static boolean isAccessKey(String content) {
        return content.strip().startsWith(PREFIX);
    }

    /**
     * Returns the exported profile contained in a scanned code, which can be passed to
     * {@link com.github.ruediste.p2psync.device.Device#importAccessKey}. Empty if it
     * is another kind of code.
     */
    public static Optional<byte[]> parse(String content) {
        if (!content.startsWith(PREFIX))
            return Optional.empty();
        try {
            return Optional.of(Base64.getUrlDecoder().decode(content.substring(PREFIX.length())));
        } catch (IllegalArgumentException e) {
            return Optional.empty();
        }
    }
}
