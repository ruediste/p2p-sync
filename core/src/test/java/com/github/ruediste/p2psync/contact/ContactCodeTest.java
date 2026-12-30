package com.github.ruediste.p2psync.contact;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Optional;

import org.junit.jupiter.api.Test;

import com.github.ruediste.p2psync.profile.AccessKeyQrCode;
import com.github.ruediste.p2psync.profile.DeviceProfileConfigs;
import com.github.ruediste.p2psync.profile.ProfileNames;

/** Tests the code given to others, and the names contained in it. */
class ContactCodeTest {
    /**
     * Creates codes for different names, and puts them into a text. Verifies that the same
     * ID and name are found.
     */
    @Test
    void codeIsFoundInText() {
        for (String name : List.of("", "Alice", "Zoë 日本", "x".repeat(ProfileNames.MAX_BYTES))) {
            var config = DeviceProfileConfigs.generate(name);
            var code = ContactCode.of(config);
            assertEquals(new ContactCode(DeviceProfileConfigs.profileId(config), name), code);
            for (String text : List.of(code.text(), "Hi,\nmy code: " + code.text() + ". See you", code.text() + "\n"))
                assertEquals(Optional.of(code), ContactCode.find(text));
        }
    }

    /**
     * Verifies that a text without a code, codes which are incomplete or changed, and an
     * access key are not accepted, and that the latter is recognized.
     */
    @Test
    void otherTextsAreRefused() {
        var config = DeviceProfileConfigs.generate("Alice");
        String code = ContactCode.of(config).text();
        String accessKey = "p2psync-access-key:abc";
        for (String text : List.of("", "Alice", "p2psync-contact:", "p2psync-contact:AAAA", accessKey,
                code.substring(0, code.length() - 1), code.substring(0, 40),
                code.substring(0, 40) + (code.charAt(40) == 'A' ? 'B' : 'A') + code.substring(41)))
            assertEquals(Optional.empty(), ContactCode.find(text), text);
        assertTrue(AccessKeyQrCode.isAccessKey(accessKey));
        assertTrue(!AccessKeyQrCode.isAccessKey(code));
    }

    /**
     * Verifies that characters disturbing the surrounding text are removed from names,
     * that emojis stay intact, and that long names are shortened between two characters.
     */
    @Test
    void namesAreCleaned() {
        assertEquals("Alice Smith", ProfileNames.clean("  Alice\n\tSmith\0 "));
        assertEquals("Alice", ProfileNames.clean("\u202EAlice\u2066"));
        String family = "\uD83D\uDC68\u200D\uD83D\uDC67";
        assertEquals(family, ProfileNames.clean(family));
        String longName = ProfileNames.clean("a" + "\uD83D\uDC68".repeat(100));
        assertEquals(197, longName.getBytes(StandardCharsets.UTF_8).length);
        assertEquals("a" + "\uD83D\uDC68".repeat(49), longName);
    }
}
