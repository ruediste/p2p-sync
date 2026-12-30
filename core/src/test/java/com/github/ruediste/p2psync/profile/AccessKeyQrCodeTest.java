package com.github.ruediste.p2psync.profile;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.Arrays;
import java.util.Optional;

import org.junit.jupiter.api.Test;

import com.github.ruediste.p2psync.util.QrCodes;

/**
 * Tests transferring an exported profile by a QR code, using a simulated camera.
 */
class AccessKeyQrCodeTest {
    /**
     * An image of the code, as a camera would see it: with a grey background, rows
     * which are longer than the image, and rotated by 180 degrees if requested.
     */
    private static Optional<String> photograph(boolean[][] code, int scale, boolean rotated) {
        int border = 40;
        int size = code.length * scale + 2 * border;
        int stride = size + 16;
        var image = new byte[stride * size];
        Arrays.fill(image, (byte) 120);
        for (int y = 0; y < code.length * scale; y++) {
            for (int x = 0; x < code.length * scale; x++) {
                int row = rotated ? size - 1 - border - y : y + border;
                int column = rotated ? size - 1 - border - x : x + border;
                image[row * stride + column] = (byte) (code[y / scale][x / scale] ? 30 : 230);
            }
        }
        return QrCodes.scan(image, stride, size, size);
    }

    /**
     * Scans the code of profiles with different names. Verifies that the exported
     * data is the same, and that it can be parsed.
     */
    @Test
    void exportedProfileIsScanned() {
        for (String name : new String[] { "", "Alice", "Zoë 日本", "x".repeat(400) }) {
            var config = DeviceProfileConfigs.generate(name);
            byte[] exported = DeviceProfileConfigs.serialize(config);
            for (boolean rotated : new boolean[] { false, true }) {
                var content = photograph(AccessKeyQrCode.create(exported), 5, rotated).orElseThrow();
                byte[] scanned = AccessKeyQrCode.parse(content).orElseThrow();
                assertArrayEquals(exported, scanned);
                assertEquals(config, DeviceProfileConfigs.parse(scanned));
            }
        }
    }

    /**
     * Verifies that images without a code and codes with another content are
     * recognized as such, and that a name which is too long is refused.
     */
    @Test
    void otherContentIsRefused() {
        assertEquals(Optional.empty(), QrCodes.scan(new byte[200 * 200], 200, 200, 200));
        assertEquals(Optional.empty(), AccessKeyQrCode.parse("https://example.com"));
        assertEquals(Optional.empty(), AccessKeyQrCode.parse("p2psync-access-key:%%%"));
        byte[] tooLong = DeviceProfileConfigs.serialize(DeviceProfileConfigs.generate("x".repeat(1000)));
        assertThrows(IllegalArgumentException.class, () -> AccessKeyQrCode.create(tooLong));
    }
}
