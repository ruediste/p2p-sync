package com.github.ruediste.p2psync.ui;

import java.awt.BorderLayout;
import java.awt.Component;
import java.awt.event.ActionEvent;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.util.List;
import java.util.function.Consumer;
import java.util.function.Function;

import javax.swing.AbstractAction;
import javax.swing.Box;
import javax.swing.DefaultListCellRenderer;
import javax.swing.DefaultListModel;
import javax.swing.JButton;
import javax.swing.JComponent;
import javax.swing.JLabel;
import javax.swing.JList;
import javax.swing.JPanel;
import javax.swing.JScrollPane;
import javax.swing.JTextField;
import javax.swing.KeyStroke;
import javax.swing.ListCellRenderer;
import javax.swing.ListSelectionModel;
import javax.swing.SwingUtilities;
import javax.swing.border.EmptyBorder;
import javax.swing.event.DocumentEvent;
import javax.swing.event.DocumentListener;

import com.github.ruediste.p2psync.contact.PersonSearch;

/**
 * A list of people with a search field above it. While typing, the arrow keys select a person, and
 * Enter chooses the selected one. The list can be updated at any time, without losing the search
 * text or the selection. Must be used on the EDT.
 *
 * @param <T> describes a person
 */
public final class PersonList<T> extends JPanel {
    private static final long serialVersionUID = 1L;

    private final transient Function<T, ?> key;
    private final transient Function<T, String> name;
    private final String emptyText;

    private final JTextField search = Theme.textField(16);
    private final DefaultListModel<T> model = new DefaultListModel<>();
    private final JList<T> list = new JList<>(model);
    private final JScrollPane scroll = Theme.scroll(list);
    private final JLabel nobody = Theme.muted("");
    private final JPanel empty = Theme.column();

    /** Everybody, including those not found. */
    private transient List<T> people = List.of();
    /** The {@link #key} of the selected person, who might not be found by the current text. */
    private transient Object selected;
    private boolean selectFirst;
    private transient Consumer<T> onSelected = person -> {
    };
    private transient Consumer<T> onChosen = person -> {
    };
    /** Set while the list is changed by the application. */
    private boolean updating;

    /**
     * @param listName   the component name of the list. The names of the others start with it
     * @param key        identifies a person while the name changes
     * @param name       as it is displayed, this is what is searched
     * @param emptyText  shown if there is nobody at all
     * @param addContact lets the user add a contact
     */
    public PersonList(String listName, Function<T, ?> key, Function<T, String> name, String emptyText,
            Runnable addContact) {
        super(new BorderLayout(0, 8));
        this.key = key;
        this.name = name;
        this.emptyText = emptyText;
        setOpaque(false);

        search.setName(listName + "-search");
        search.getAccessibleContext().setAccessibleName("Search");
        search.getDocument().addDocumentListener(new DocumentListener() {
            @Override
            public void insertUpdate(DocumentEvent event) {
                searchChanged();
            }

            @Override
            public void removeUpdate(DocumentEvent event) {
                searchChanged();
            }

            @Override
            public void changedUpdate(DocumentEvent event) {
                // only the style
            }
        });
        bind(search, "DOWN", () -> move(1));
        bind(search, "UP", () -> move(-1));
        bind(search, "ENTER", this::choose);
        JPanel field = new JPanel(new BorderLayout(8, 0));
        field.setOpaque(false);
        field.add(Theme.muted("Search"), BorderLayout.WEST);
        field.add(search, BorderLayout.CENTER);
        add(field, BorderLayout.NORTH);

        list.setName(listName);
        list.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
        list.setFont(Theme.BODY);
        list.setForeground(Theme.INK);
        list.setSelectionBackground(Theme.GREEN_SOFT);
        list.setSelectionForeground(Theme.INK);
        list.setCellRenderer(new NameRenderer());
        list.addListSelectionListener(event -> {
            if (event.getValueIsAdjusting() || updating)
                return;
            T person = list.getSelectedValue();
            selected = person == null ? null : key.apply(person);
            onSelected.accept(person);
        });
        bind(list, "ENTER", this::choose);
        list.addMouseListener(new MouseAdapter() {
            @Override
            public void mouseClicked(MouseEvent event) {
                int index = list.locationToIndex(event.getPoint());
                if (SwingUtilities.isLeftMouseButton(event) && index >= 0
                        && list.getCellBounds(index, index).contains(event.getPoint()))
                    choose();
            }
        });
        scroll.getViewport().setBackground(Theme.CARD);

        empty.setBorder(new EmptyBorder(4, 2, 4, 2));
        nobody.setName(listName + "-empty");
        nobody.setAlignmentX(LEFT_ALIGNMENT);
        empty.add(nobody);
        empty.add(Box.createVerticalStrut(8));
        JButton add = Theme.secondaryButton("Add contact");
        add.setName(listName + "-addContact");
        add.setAlignmentX(LEFT_ALIGNMENT);
        add.addActionListener(event -> addContact.run());
        empty.add(add);
        JPanel center = new JPanel(new BorderLayout());
        center.setOpaque(false);
        center.add(empty, BorderLayout.NORTH);
        center.add(scroll, BorderLayout.CENTER);
        add(center, BorderLayout.CENTER);
        update();
    }

    private static void bind(JComponent component, String key, Runnable action) {
        component.getInputMap().put(KeyStroke.getKeyStroke(key), "personList-" + key);
        component.getActionMap().put("personList-" + key, new AbstractAction() {
            private static final long serialVersionUID = 1L;

            @Override
            public void actionPerformed(ActionEvent event) {
                action.run();
            }
        });
    }

    /**
     * @param onSelected called when the user selects a person, who is not chosen yet. {@code null} if
     *                   the person is not selected anymore
     */
    public void onSelected(Consumer<T> onSelected) {
        this.onSelected = onSelected;
    }

    /** @param onChosen called when the user clicks a person, or presses Enter */
    public void onChosen(Consumer<T> onChosen) {
        this.onChosen = onChosen;
    }

    /** Selects the first person found while typing. Otherwise, typing does not change the selection. */
    public void selectFirstFound() {
        selectFirst = true;
    }

    public void setCellRenderer(ListCellRenderer<? super T> renderer) {
        list.setCellRenderer(renderer);
    }

    /** @param people everybody, in the order to be shown. The search text and the selection remain. */
    public void setPeople(List<T> people) {
        if (people.equals(this.people))
            return;
        this.people = List.copyOf(people);
        if (this.people.stream().noneMatch(person -> key.apply(person).equals(selected)))
            selected = null;
        update();
        if (list.getSelectedValue() == null)
            preselect();
    }

    /** The selected person, or {@code null} if there is none, or if it is not found. */
    public T selected() {
        return list.getSelectedValue();
    }

    /** @param person {@code null} to clear the selection. Does not scroll. */
    public void select(T person) {
        selected = person == null ? null : key.apply(person);
        restoreSelection();
    }

    public void scrollToSelected() {
        if (list.getSelectedIndex() >= 0)
            list.ensureIndexIsVisible(list.getSelectedIndex());
    }

    /** Removes the search text and the selection. */
    public void reset() {
        search.setText("");
        select(null);
        if (!model.isEmpty())
            list.ensureIndexIsVisible(0);
    }

    public void focusSearch() {
        search.requestFocusInWindow();
    }

    private PersonSearch search() {
        return new PersonSearch(search.getText());
    }

    private void searchChanged() {
        if (selectFirst)
            selected = null;
        update();
        preselect();
        if (selectFirst && list.getSelectedValue() == null)
            onSelected.accept(null);
    }

    private void preselect() {
        if (selectFirst && !search().isEmpty() && !model.isEmpty())
            list.setSelectedIndex(0);
    }

    private void update() {
        List<T> found = search().filter(people, name);
        updating = true;
        try {
            model.clear();
            model.addAll(found);
        } finally {
            updating = false;
        }
        restoreSelection();
        search.getParent().setVisible(!people.isEmpty() || !search.getText().isEmpty());
        nobody.setText(people.isEmpty() ? emptyText : "Nobody found.");
        empty.setVisible(found.isEmpty());
        scroll.setVisible(!found.isEmpty());
        revalidate();
        repaint();
    }

    private void restoreSelection() {
        updating = true;
        try {
            list.clearSelection();
            for (int i = 0; i < model.size(); i++)
                if (key.apply(model.get(i)).equals(selected))
                    list.setSelectedIndex(i);
        } finally {
            updating = false;
        }
    }

    private void move(int offset) {
        if (model.isEmpty())
            return;
        int index = list.getSelectedIndex() < 0 ? 0
                : Math.clamp(list.getSelectedIndex() + offset, 0, model.size() - 1);
        list.setSelectedIndex(index);
        list.ensureIndexIsVisible(index);
    }

    private void choose() {
        T person = list.getSelectedValue();
        if (person != null)
            onChosen.accept(person);
    }

    private final class NameRenderer extends DefaultListCellRenderer {
        private static final long serialVersionUID = 1L;

        NameRenderer() {
            // a name must not be interpreted as HTML
            putClientProperty("html.disable", true);
        }

        @Override
        @SuppressWarnings("unchecked")
        public Component getListCellRendererComponent(JList<?> list, Object value, int index, boolean isSelected,
                boolean cellHasFocus) {
            super.getListCellRendererComponent(list, name.apply((T) value), index, isSelected, false);
            setBorder(new EmptyBorder(8, 12, 8, 12));
            return this;
        }
    }
}
