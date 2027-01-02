package com.github.ruediste.p2psync.folder;

import java.awt.Dimension;
import java.awt.event.ComponentAdapter;
import java.awt.event.ComponentEvent;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

import javax.swing.BoxLayout;
import javax.swing.JButton;
import javax.swing.JComponent;
import javax.swing.JMenuItem;
import javax.swing.JPanel;
import javax.swing.JPopupMenu;

import com.github.ruediste.p2psync.ui.Theme;

/**
 * Shows the path of a directory. Each part can be selected, to go up several
 * levels at once. If there is not enough space, the first parts are in a menu.
 * Must be used on the EDT.
 */
final class DirectoryPathBar extends JPanel {
    private final Consumer<DirectoryPath> open;
    private String label = "";
    private DirectoryPath path = DirectoryPath.ROOT;

    /** @param open called with the path selected */
    DirectoryPathBar(Consumer<DirectoryPath> open) {
        this.open = open;
        setLayout(new BoxLayout(this, BoxLayout.X_AXIS));
        setOpaque(false);
        setName("folderPath");
        addComponentListener(new ComponentAdapter() {
            @Override
            public void componentResized(ComponentEvent event) {
                rebuild();
            }
        });
    }

    /** @param label the name of the shared folder */
    void show(String label, DirectoryPath path) {
        // keep the components while the user might be using them
        if (label.equals(this.label) && path.equals(this.path))
            return;
        this.label = label;
        this.path = path;
        rebuild();
    }

    private void rebuild() {
        int count = path.parts().size();
        List<JComponent> components = build(0);
        for (int hidden = 1; hidden <= count && getWidth() > 0 && width(components) > getWidth(); hidden++)
            components = build(hidden);
        removeAll();
        components.forEach(this::add);
        revalidate();
        repaint();
    }

    private static int width(List<JComponent> components) {
        return components.stream().mapToInt(component -> component.getPreferredSize().width).sum();
    }

    /** @param hidden the number of parts which are in the menu */
    private List<JComponent> build(int hidden) {
        int count = path.parts().size();
        var result = new ArrayList<JComponent>();
        if (hidden > 0) {
            var more = part(Theme.ghostButton("\u2026"), "folderPathMore");
            more.getAccessibleContext().setAccessibleName("Show the folders above");
            more.addActionListener(event -> {
                var menu = new JPopupMenu();
                for (int i = 0; i < hidden; i++) {
                    DirectoryPath target = path.first(i);
                    var item = new JMenuItem();
                    item.putClientProperty("html.disable", true);
                    item.setText(name(i));
                    item.setName("folderPathMenu-" + i);
                    item.addActionListener(ignored -> open.accept(target));
                    menu.add(item);
                }
                menu.show(more, 0, more.getHeight());
            });
            result.add(more);
        }
        for (int i = hidden; i <= count; i++) {
            if (i > 0)
                result.add(Theme.muted("/"));
            DirectoryPath target = path.first(i);
            if (i < count) {
                var button = part(Theme.ghostButton(""), "folderPath-" + i);
                button.setText(name(i));
                button.addActionListener(event -> open.accept(target));
                result.add(button);
            } else {
                var shown = part(Theme.subheading(""), "folderPath-" + i);
                shown.setText(name(i));
                shown.setBorder(Theme.ghostButton("").getBorder());
                result.add(shown);
            }
        }
        return result;
    }

    private static <T extends JComponent> T part(T component, String name) {
        // names can come from other profiles
        component.putClientProperty("html.disable", true);
        component.setName(name);
        if (component instanceof JButton button)
            button.setFont(Theme.SUBHEADING);
        return component;
    }

    private String name(int index) {
        return index == 0 ? label : path.parts().get(index - 1).name();
    }

    /** Uses the available width, so more of the path is shown when there is more. */
    @Override
    public Dimension getMaximumSize() {
        return new Dimension(Integer.MAX_VALUE, getPreferredSize().height);
    }

    /** A long path must not widen the page. */
    @Override
    public Dimension getMinimumSize() {
        return new Dimension(0, getPreferredSize().height);
    }
}
