package com.github.ruediste.p2psync.photo;

import java.awt.Color;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Random;

import javax.imageio.ImageIO;

import com.github.ruediste.p2psync.photo.PhotoService.PhotoFile;

/** Creates real image files. */
final class TestImages {
    private TestImages() {
    }

    /** An image whose left quarter has another color. */
    static BufferedImage image(int width, int height, Color left, Color right) {
        var image = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
        var graphics = image.createGraphics();
        graphics.setColor(right);
        graphics.fillRect(0, 0, width, height);
        graphics.setColor(left);
        graphics.fillRect(0, 0, width / 4, height);
        graphics.dispose();
        return image;
    }

    /** An image with a gradient, some shapes and a little noise, in a quality which can be reduced. */
    static byte[] detailedPhoto(int width, int height, long seed) throws IOException {
        var random = new Random(seed);
        var image = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
        for (int y = 0; y < height; y++)
            for (int x = 0; x < width; x++) {
                int noise = random.nextInt(6);
                image.setRGB(x, y, new Color(60 + 120 * x / width + noise, 90 + 100 * y / height + noise, 170 + noise).getRGB());
            }
        var graphics = image.createGraphics();
        for (int i = 0; i < 60; i++) {
            graphics.setColor(Color.getHSBColor(random.nextFloat(), 0.5f, 0.8f));
            graphics.fillOval(random.nextInt(width), random.nextInt(height), 10 + random.nextInt(90), 10 + random.nextInt(90));
        }
        graphics.dispose();
        var out = new ByteArrayOutputStream();
        Images.writeJpeg(image, 0.99f, out);
        return out.toByteArray();
    }

    static byte[] encode(BufferedImage image, String format) throws IOException {
        var out = new ByteArrayOutputStream();
        ImageIO.write(image, format, out);
        return out.toByteArray();
    }

    private static ByteBuffer entry(ByteBuffer tiff, int tag, int type, int count) {
        return tiff.putShort((short) tag).putShort((short) type).putInt(count);
    }

    /** Inserts metadata into a JPEG file. */
    static byte[] withExif(byte[] jpeg, int orientation, String time, String offset) {
        var tiff = ByteBuffer.allocate(200);
        tiff.put("MM".getBytes(StandardCharsets.US_ASCII)).putShort((short) 42).putInt(8);
        tiff.putShort((short) 2);
        entry(tiff, 0x0112, 3, 1).putShort((short) orientation).putShort((short) 0);
        entry(tiff, 0x8769, 4, 1).putInt(50);
        tiff.position(50);
        tiff.putShort((short) 2);
        entry(tiff, 0x9003, 2, time.length() + 1).putInt(100);
        entry(tiff, 0x9011, 2, offset.length() + 1).putInt(150);
        tiff.position(100);
        tiff.put(time.getBytes(StandardCharsets.US_ASCII));
        tiff.position(150);
        tiff.put(offset.getBytes(StandardCharsets.US_ASCII));
        var out = new ByteArrayOutputStream();
        out.write(jpeg, 0, 2);
        out.writeBytes(ByteBuffer.allocate(10).putShort((short) 0xFFE1).putShort((short) (2 + 6 + tiff.capacity()))
                .put("Exif\0\0".getBytes(StandardCharsets.US_ASCII)).array());
        out.writeBytes(tiff.array());
        out.write(jpeg, 2, jpeg.length - 2);
        return out.toByteArray();
    }

    static PhotoFile file(String name, byte[] data, long time) {
        return new PhotoFile() {
            @Override
            public String name() {
                return name;
            }

            @Override
            public long size() {
                return data.length;
            }

            @Override
            public long modifiedAt() {
                return time;
            }

            @Override
            public InputStream open() {
                return new ByteArrayInputStream(data);
            }
        };
    }
}
