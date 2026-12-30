package com.github.ruediste.p2psync.profile;

import java.awt.Color;
import java.awt.Dimension;
import java.awt.Graphics;

import javax.swing.JComponent;

/** Paints a QR code as large as possible, in black on white. */
final class QrCodeComponent extends JComponent {
    private static final long serialVersionUID = 1L;
    private static final int PREFERRED_SIZE = 360;

    private final boolean[][] code;

    QrCodeComponent(boolean[][] code) {
        this.code = code;
        // whole pixels, so all modules have the same size
        int size = Math.max(3, PREFERRED_SIZE / code.length) * code.length;
        setPreferredSize(new Dimension(size, size));
    }

    @Override
    protected void paintComponent(Graphics graphics) {
        int scale = Math.max(1, Math.min(getWidth(), getHeight()) / code.length);
        int left = (getWidth() - scale * code.length) / 2;
        int top = (getHeight() - scale * code.length) / 2;
        graphics.setColor(Color.WHITE);
        graphics.fillRect(left, top, scale * code.length, scale * code.length);
        graphics.setColor(Color.BLACK);
        for (int y = 0; y < code.length; y++) {
            for (int x = 0; x < code.length; x++) {
                if (code[y][x])
                    graphics.fillRect(left + x * scale, top + y * scale, scale, scale);
            }
        }
    }
}
