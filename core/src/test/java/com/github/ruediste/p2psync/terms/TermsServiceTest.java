package com.github.ruediste.p2psync.terms;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.regex.Pattern;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.github.ruediste.p2psync.device.Device;

class TermsServiceTest {
    @TempDir
    Path tempDir;

    /**
     * Accepts the terms on a device without a profile. Verifies that this is still known
     * after opening the device again and creating a profile, and that a later version has
     * to be accepted again.
     */
    @Test
    void acceptedVersionIsStored() {
        String file = tempDir.resolve("device.db").toString();
        try (Device device = new Device()) {
            device.start(file);
            assertFalse(device.terms.isAccepted());
            assertFalse(device.terms.isChanged());
            device.terms.accept();
            assertTrue(device.terms.isAccepted());
        }
        try (Device device = new Device()) {
            device.start(file);
            device.createProfile("Alice");
            assertTrue(device.terms.isAccepted());
            var later = new TermsService(device, TermsService.VERSION + 1);
            assertFalse(later.isAccepted());
            assertTrue(later.isChanged());
            later.accept();
            assertTrue(later.isAccepted());
            assertTrue(device.terms.isAccepted());
        }
    }

    /**
     * Verifies that the build contains the texts, and that they only use the formatting
     * which is converted to plain text.
     */
    @Test
    void textsAreConverted() {
        var formatting = Pattern.compile("[*_`{}\\[\\]]|^---|^#|\\(/|\\(#", Pattern.MULTILINE);
        for (LegalTexts text : LegalTexts.values()) {
            var matcher = formatting.matcher(text.text());
            assertFalse(matcher.find(), () -> text + " contains " + matcher.group());
        }
        assertTrue(LegalTexts.TERMS.text().startsWith("Terms of use of P2P Sync\n"));
        assertTrue(LegalTexts.PRIVACY_POLICY.text().startsWith("Privacy policy of P2P Sync\n"));
        assertEquals("Title\n\n\u2022 one (https://example.com)\n\u2022 two",
                LegalTexts.toPlainText("---\na: b\n---\n# Title\n\n- [one](https://example.com)\n- [two](#two)\n"));
    }
}
