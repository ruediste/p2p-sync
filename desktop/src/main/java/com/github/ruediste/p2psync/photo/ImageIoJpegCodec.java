package com.github.ruediste.p2psync.photo;

import java.io.ByteArrayOutputStream;
import java.io.IOException;

import javax.imageio.IIOImage;
import javax.imageio.ImageIO;
import javax.imageio.ImageWriteParam;
import javax.imageio.stream.MemoryCacheImageOutputStream;

/** JPEG by the encoder of the JDK. It only supports a lower resolution for colors (4:2:0). */
final class ImageIoJpegCodec implements PhotoCodec {
    @Override
    public String name() {
        return "jpeg420";
    }

    @Override
    public int lowestQuality() {
        return 50;
    }

    @Override
    public int highestQuality() {
        return 98;
    }

    @Override
    public int typicalQuality() {
        return 90;
    }

    @Override
    public byte[] encode(PhotoImage image, int quality, JpegMetadata metadata) throws IOException {
        var out = new ByteArrayOutputStream();
        var writer = ImageIO.getImageWritersByFormatName("jpeg").next();
        try (var stream = new MemoryCacheImageOutputStream(out)) {
            writer.setOutput(stream);
            var parameters = writer.getDefaultWriteParam();
            parameters.setCompressionMode(ImageWriteParam.MODE_EXPLICIT);
            parameters.setCompressionQuality(quality / 100f);
            writer.write(null, new IIOImage(((DesktopPhoto) image).toBufferedImage(), null, null), parameters);
        } finally {
            writer.dispose();
        }
        return metadata == null ? out.toByteArray() : metadata.addTo(out.toByteArray());
    }

    @Override
    public PhotoImage decode(byte[] data, PhotoImage source) throws IOException {
        return decodeJpeg(data, source);
    }

    static PhotoImage decodeJpeg(byte[] data, PhotoImage source) throws IOException {
        var image = DesktopPhoto.read(data);
        return new DesktopPhoto(image.width(), image.height(), image.rgb(), ((DesktopPhoto) source).colorSpace());
    }

    @Override
    public PhotoImage create(PixelImage image) {
        return DesktopPhoto.of(image);
    }
}
