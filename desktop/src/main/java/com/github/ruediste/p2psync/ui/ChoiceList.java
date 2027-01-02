package com.github.ruediste.p2psync.ui;

import java.util.List;
import java.util.Objects;
import java.util.function.Consumer;

import javax.swing.DefaultComboBoxModel;
import javax.swing.JComboBox;
import javax.swing.SwingUtilities;
import javax.swing.event.PopupMenuEvent;
import javax.swing.event.PopupMenuListener;

/**
 * A combo box whose entries change while it is shown, for example during the synchronization.
 * Replacing the model closes an open list. So nothing is done if the entries are the same, and while the
 * list is open, a change waits until it is closed.
 *
 * @param <T> has to implement {@code equals}
 */
public final class ChoiceList<T> extends JComboBox<T> {
    private static final long serialVersionUID = 1L;

    private transient List<T> entries = List.of();
    /** What to show after the list has been closed, {@code null} if nothing has changed. */
    private transient List<T> waiting;
    private transient T waitingSelection;
    /** Set while the entries are replaced, to ignore the resulting events. */
    private boolean updating;

    /** @param onSelected called if the user selects an entry, also if it is the same one again */
    public ChoiceList(Consumer<T> onSelected) {
        addActionListener(event -> {
            T selected = selected();
            if (updating || selected == null)
                return;
            waitingSelection = selected;
            onSelected.accept(selected);
        });
        addPopupMenuListener(new PopupMenuListener() {
            @Override
            public void popupMenuWillBecomeVisible(PopupMenuEvent event) {
                // the entries are up to date
            }

            @Override
            public void popupMenuWillBecomeInvisible(PopupMenuEvent event) {
                // the selected entry is set first
                SwingUtilities.invokeLater(ChoiceList.this::showWaiting);
            }

            @Override
            public void popupMenuCanceled(PopupMenuEvent event) {
                // also becomes invisible
            }
        });
    }

    /** {@code null} if there are no entries. */
    public T selected() {
        return getItemAt(getSelectedIndex());
    }

    /**
     * Shows the entries, as soon as the list is not open.
     *
     * @param selected the first entry is selected if it is not one of them
     */
    public void update(List<T> entries, T selected) {
        waiting = List.copyOf(entries);
        waitingSelection = selected;
        showWaiting();
    }

    private void showWaiting() {
        if (waiting == null || isPopupVisible())
            return;
        var current = waiting;
        waiting = null;
        T selection = waitingSelection != null && current.contains(waitingSelection) ? waitingSelection
                : current.isEmpty() ? null : current.get(0);
        updating = true;
        try {
            if (!current.equals(entries)) {
                entries = current;
                var model = new DefaultComboBoxModel<T>();
                model.addAll(current);
                setModel(model);
                revalidate();
            }
            if (!Objects.equals(selection, getSelectedItem()))
                setSelectedItem(selection);
        } finally {
            updating = false;
        }
    }
}
