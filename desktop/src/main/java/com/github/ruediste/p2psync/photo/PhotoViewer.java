package com.github.ruediste.p2psync.photo;

import java.awt.BorderLayout;
import java.awt.Color;
import java.awt.Dimension;
import java.awt.Graphics;
import java.awt.event.KeyEvent;
import java.awt.image.BufferedImage;
import java.text.DateFormat;
import java.time.ZoneOffset;
import java.util.Date;
import java.util.TimeZone;

import javax.swing.JComponent;
import javax.swing.JDialog;
import javax.swing.JLabel;
import javax.swing.JPanel;
import javax.swing.KeyStroke;
import javax.swing.border.EmptyBorder;

import com.github.ruediste.p2psync.identity.ProfileId;
import com.github.ruediste.p2psync.profile.ProfileActions;
import com.github.ruediste.p2psync.ui.Background;
import com.github.ruediste.p2psync.ui.Theme;

/**
 * Shows the display preview of a photo in a window. The thumbnail is shown until it is
 * available.
 */
final class PhotoViewer extends JDialog {
    private static final long serialVersionUID = 1L;

    private transient BufferedImage image;

    PhotoViewer(ProfileActions actions, ProfileId profile, PhotoEntry photo, BufferedImage thumbnail) {
        super(actions.frame(), photo.name());
        setName("photoViewer");
        setDefaultCloseOperation(DISPOSE_ON_CLOSE);
        image = thumbnail;
        var canvas = new JComponent() {
            private static final long serialVersionUID = 1L;

            @Override
            protected void paintComponent(Graphics graphics) {
                graphics.setColor(Color.BLACK);
                graphics.fillRect(0, 0, getWidth(), getHeight());
                if (image != null)
                    PhotosPage.paintImage(graphics, image, this, 0);
            }
        };
        canvas.setPreferredSize(new Dimension(900, 640));
        JLabel status = Theme.muted("Loading the photo …");
        status.setName("photoViewerStatus");
        status.setBorder(new EmptyBorder(8, 12, 8, 12));
        JPanel panel = new JPanel(new BorderLayout());
        panel.setBackground(Theme.PAPER);
        panel.add(canvas, BorderLayout.CENTER);
        panel.add(status, BorderLayout.SOUTH);
        setContentPane(panel);
        getRootPane().registerKeyboardAction(event -> dispose(), KeyStroke.getKeyStroke(KeyEvent.VK_ESCAPE, 0),
                JComponent.WHEN_IN_FOCUSED_WINDOW);
        pack();
        setLocationRelativeTo(actions.frame());

        String description = description(photo);
        Background.run(() -> PhotosPage.decode(actions.device.photos.displayPreview(profile, photo)), result -> {
            if (result != null)
                image = result;
            status.setText(result != null ? description
                    : description + ". Connect to another device with this photo to see it in full quality.");
            canvas.repaint();
        }, error -> status.setText(description + ". The photo could not be loaded."));
    }

    private static String description(PhotoEntry photo) {
        var format = DateFormat.getDateTimeInstance(DateFormat.LONG, DateFormat.SHORT);
        // the time at the place where it was taken
        if (photo.utcOffsetMinutes() != null)
            format.setTimeZone(TimeZone.getTimeZone(ZoneOffset.ofTotalSeconds(photo.utcOffsetMinutes() * 60)));
        return format.format(new Date(photo.takenAt())) + (photo.duration() > 0 ? ", video" : "");
    }
}
