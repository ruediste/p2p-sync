package com.github.ruediste.p2psync.profile;

import java.nio.charset.StandardCharsets;

/**
 * The names people choose for their profile. They are passed on to others, who
 * must not trust them.
 */
public final class ProfileNames {
    /** In UTF-8. */
    public static final int MAX_BYTES = 200;

    private ProfileNames() {
    }

    /**
     * The name without characters which could disturb the text around it, such as line
     * breaks and those changing the writing direction. Shortened to
     * {@link #MAX_BYTES}. Can be empty.
     */
    public static String clean(String name) {
        // the joiners are part of emojis and of some scripts
        String result = name.replaceAll("[\\s\\p{Cntrl}]+", " ")
                .replaceAll("[\\p{Cf}\\p{Zl}\\p{Zp}&&[^\\x{200C}\\x{200D}]]", "").strip();
        int end = result.length();
        while (result.substring(0, end).getBytes(StandardCharsets.UTF_8).length > MAX_BYTES)
            end = result.offsetByCodePoints(end, -1);
        return result.substring(0, end).strip();
    }

    /** @throws IllegalArgumentException if a name received is too long */
    public static void checkSize(String name) {
        if (name.getBytes(StandardCharsets.UTF_8).length > MAX_BYTES)
            throw new IllegalArgumentException("The name is too long");
    }
}
