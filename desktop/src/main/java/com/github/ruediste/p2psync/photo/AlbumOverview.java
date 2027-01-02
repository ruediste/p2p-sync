package com.github.ruediste.p2psync.photo;

import java.awt.BorderLayout;
import java.awt.Component;
import java.awt.Dimension;
import java.awt.Graphics;
import java.awt.event.ActionEvent;
import java.awt.event.KeyEvent;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.awt.image.BufferedImage;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Consumer;

import javax.swing.AbstractAction;
import javax.swing.Box;
import javax.swing.DefaultListModel;
import javax.swing.JButton;
import javax.swing.JComponent;
import javax.swing.JLabel;
import javax.swing.JList;
import javax.swing.JPanel;
import javax.swing.KeyStroke;
import javax.swing.ListCellRenderer;
import javax.swing.ListSelectionModel;
import javax.swing.border.EmptyBorder;

import com.github.ruediste.p2psync.identity.FullGuid;
import com.github.ruediste.p2psync.identity.ProfileId;
import com.github.ruediste.p2psync.photo.PhotoAlbumService.Album;
import com.github.ruediste.p2psync.photo.PhotoAlbumService.OpenInvitation;
import com.github.ruediste.p2psync.profile.ProfileActions;
import com.github.ruediste.p2psync.sharing.SharedUnitType;
import com.github.ruediste.p2psync.ui.Background;
import com.github.ruediste.p2psync.ui.Theme;
import com.github.ruediste.p2psync.ui.WrappingRow;

/** The albums of a profile with their covers, and the invitations which are not answered yet. */
final class AlbumOverview extends JPanel {
    private static final long serialVersionUID = 1L;
    private static final int ROW_HEIGHT = 80;

    private final transient ProfileActions actions;
    private final transient AlbumActions albumActions;
    private final transient Consumer<FullGuid> opener;
    private final JPanel invitations = Theme.column();
    private final DefaultListModel<Album> model = new DefaultListModel<>();
    private final JList<Album> list = new JList<>(model);
    private transient ProfileId profile;
    private transient List<OpenInvitation> shownInvitations = List.of();
    private transient List<Album> shownAlbums = List.of();
    /** Those of the albums shown. */
    private final transient Map<PhotoHash, BufferedImage> covers = new HashMap<>();
    private final transient Set<PhotoHash> loading = new HashSet<>();

    /** @param opener shows the album */
    AlbumOverview(ProfileActions actions, AlbumActions albumActions, Consumer<FullGuid> opener) {
        super(new BorderLayout());
        this.actions = actions;
        this.albumActions = albumActions;
        this.opener = opener;
        setOpaque(false);
        list.setName("albumList");
        list.getAccessibleContext().setAccessibleName("Albums");
        list.setBackground(Theme.PAPER);
        list.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
        list.setCellRenderer(new Renderer());
        list.setFixedCellHeight(ROW_HEIGHT);
        // as wide as the page, and the list is scrolled instead of the page
        list.setFixedCellWidth(1);
        list.setVisibleRowCount(2);
        list.addMouseListener(new MouseAdapter() {
            @Override
            public void mouseClicked(MouseEvent event) {
                int index = list.locationToIndex(event.getPoint());
                if (event.getButton() == MouseEvent.BUTTON1 && index >= 0
                        && list.getCellBounds(index, index).contains(event.getPoint()))
                    open();
            }
        });
        list.getInputMap().put(KeyStroke.getKeyStroke(KeyEvent.VK_ENTER, 0), "open");
        list.getActionMap().put("open", new AbstractAction() {
            private static final long serialVersionUID = 1L;

            @Override
            public void actionPerformed(ActionEvent event) {
                open();
            }
        });
        add(invitations, BorderLayout.NORTH);
        add(Theme.scroll(list), BorderLayout.CENTER);
    }

    private void open() {
        var album = list.getSelectedValue();
        if (album != null)
            opener.accept(album.info().id());
    }

    /** Only updates what has changed. The selection and the visible part remain. */
    void show(ProfileId profile, List<Album> albums, List<OpenInvitation> openInvitations) {
        if (!profile.equals(this.profile)) {
            covers.clear();
            loading.clear();
        }
        this.profile = profile;
        if (!openInvitations.equals(shownInvitations)) {
            shownInvitations = openInvitations;
            invitations.removeAll();
            openInvitations.forEach(this::addInvitation);
            invitations.revalidate();
            invitations.repaint();
        }
        if (albums.equals(shownAlbums))
            return;
        shownAlbums = albums;
        covers.keySet().retainAll(albums.stream().map(Album::cover).filter(Objects::nonNull).toList());
        var selected = list.getSelectedValue();
        model.clear();
        model.addAll(albums);
        for (int i = 0; i < albums.size(); i++) {
            if (selected != null && albums.get(i).info().id().equals(selected.info().id()))
                list.setSelectedIndex(i);
        }
    }

    private void addInvitation(OpenInvitation invitation) {
        var invite = invitation.invite();
        JPanel card = Theme.card(Theme.GREEN_SOFT);
        card.setBorder(new EmptyBorder(10, 14, 10, 14));
        // the names come from another profile
        var text = plain(Theme.subheading(""));
        text.setName("albumInvitation");
        text.setText(invitation.sender().text() + " invites you to the album " + invite.safeLabel());
        card.add(text);
        card.add(plain(Theme.muted("You " + invite.role().description(SharedUnitType.ALBUM) + ".")));
        card.add(Box.createVerticalStrut(8));
        JButton join = Theme.primaryButton("Join album");
        join.setName("joinAlbum");
        join.addActionListener(event -> albumActions.join(profile, invite));
        JButton notNow = Theme.secondaryButton("Not now");
        notNow.setName("postponeAlbum");
        notNow.addActionListener(event -> albumActions.postpone(profile, invite));
        card.add(new WrappingRow(8, join, notNow));
        invitations.add(card);
        invitations.add(Box.createVerticalStrut(8));
    }

    private static JLabel plain(JLabel label) {
        label.putClientProperty("html.disable", true);
        return label;
    }

    private BufferedImage cover(Album album) {
        var photo = album.cover();
        if (photo == null)
            return null;
        var image = covers.get(photo);
        if (image == null && loading.add(photo)) {
            var collection = PhotoCollection.album(profile, album.info().id());
            Background.run(() -> PhotosPage.decode(actions.device.photos.thumbnail(collection, photo)), result -> {
                loading.remove(photo);
                if (result != null && collection.profile().equals(profile)) {
                    covers.put(photo, result);
                    list.repaint();
                }
            }, error -> loading.remove(photo));
        }
        return image;
    }

    private final class Renderer extends JPanel implements ListCellRenderer<Album> {
        private static final long serialVersionUID = 1L;
        private final JLabel name = plain(Theme.subheading(""));
        private final JLabel description = plain(Theme.muted(""));
        private transient Album album;

        Renderer() {
            super(new BorderLayout(12, 0));
            setBorder(new EmptyBorder(8, 8, 8, 8));
            var image = new JComponent() {
                private static final long serialVersionUID = 1L;

                @Override
                protected void paintComponent(Graphics graphics) {
                    // the list also asks for albums which are not visible
                    var cover = cover(album);
                    graphics.setColor(Theme.LINE);
                    if (cover == null)
                        graphics.fillRect(0, 0, getWidth(), getHeight());
                    else
                        PhotosPage.paintImage(graphics, cover, this, 0);
                }
            };
            image.setPreferredSize(new Dimension(ROW_HEIGHT - 16, ROW_HEIGHT - 16));
            add(image, BorderLayout.WEST);
            JPanel texts = Theme.column();
            texts.add(Box.createVerticalGlue());
            texts.add(name);
            texts.add(Box.createVerticalStrut(4));
            texts.add(description);
            texts.add(Box.createVerticalGlue());
            add(texts, BorderLayout.CENTER);
        }

        @Override
        public Component getListCellRendererComponent(JList<? extends Album> list, Album value, int index,
                boolean isSelected, boolean focused) {
            album = value;
            name.setText(value.info().label());
            String problem = PhotoTexts.albumProblem(value.info().state());
            description.setText(problem == null ? PhotoTexts.album(value) : problem);
            getAccessibleContext().setAccessibleName(name.getText() + ", " + description.getText());
            setBackground(isSelected ? Theme.GREEN_SOFT : Theme.PAPER);
            return this;
        }
    }
}
