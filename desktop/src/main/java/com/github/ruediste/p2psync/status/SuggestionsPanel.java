package com.github.ruediste.p2psync.status;

import java.awt.BorderLayout;
import java.awt.Component;
import java.util.List;
import java.util.function.Consumer;

import javax.swing.Box;
import javax.swing.JButton;
import javax.swing.JComponent;
import javax.swing.JPanel;

import com.github.ruediste.p2psync.ui.Theme;

/** Suggests the next steps, see {@link SuggestionService}. Must be used on the EDT. */
public final class SuggestionsPanel {
    public final JPanel component = Theme.card();
    private final Consumer<Suggestion> open;
    private final Runnable hide;
    private List<Suggestion> shown = List.of();

    /** @param open called with the selected suggestion */
    public SuggestionsPanel(Consumer<Suggestion> open, Runnable hide) {
        this.open = open;
        this.hide = hide;
        component.setName("nextSteps");
        component.setVisible(false);
    }

    public boolean shows(Suggestion suggestion) {
        return shown.contains(suggestion);
    }

    /** Not visible if there are none. */
    public void show(List<Suggestion> suggestions) {
        if (suggestions.equals(shown))
            return;
        shown = suggestions;
        component.removeAll();
        JButton hideButton = Theme.ghostButton("Hide suggestions");
        hideButton.setName("nextSteps-hide");
        hideButton.addActionListener(event -> hide.run());
        component.add(row(Theme.subheading("Next steps"), hideButton));
        for (var suggestion : suggestions) {
            JButton button = suggestion == suggestions.getFirst() ? Theme.primaryButton(action(suggestion))
                    : Theme.secondaryButton(action(suggestion));
            button.setName("nextSteps-" + name(suggestion));
            button.addActionListener(event -> open.accept(suggestion));
            component.add(Box.createVerticalStrut(8));
            component.add(row(Theme.muted(Theme.html(text(suggestion))), button));
        }
        component.setVisible(!suggestions.isEmpty());
        component.revalidate();
        component.repaint();
    }

    private static JPanel row(JComponent text, JButton button) {
        var row = new JPanel(new BorderLayout(16, 0));
        row.setOpaque(false);
        row.setAlignmentX(Component.LEFT_ALIGNMENT);
        row.add(text, BorderLayout.CENTER);
        row.add(button, BorderLayout.EAST);
        return row;
    }

    private static String name(Suggestion suggestion) {
        return switch (suggestion) {
            case ADD_DEVICE -> "addDevice";
            case ADD_CONTACT -> "addContact";
            case WRITE_MESSAGE -> "writeMessage";
            case ADD_FOLDER -> "addFolder";
            case BACK_UP_PHOTOS -> "backUpPhotos";
        };
    }

    private static String text(Suggestion suggestion) {
        return switch (suggestion) {
            case ADD_DEVICE -> "Add another device, so nothing is lost if this one breaks.";
            case ADD_CONTACT -> "Exchange the contact code with somebody to write messages and share files.";
            case WRITE_MESSAGE -> "Write a message to one of your contacts.";
            case ADD_FOLDER -> "Create a folder to have its files on all your devices, or share it with others.";
            case BACK_UP_PHOTOS -> "Back up the photos of your phone. Add it as another device, and switch on the backup "
                    + "there.";
        };
    }

    private static String action(Suggestion suggestion) {
        return switch (suggestion) {
            case ADD_DEVICE -> "Add a device";
            case ADD_CONTACT -> "Add contact";
            case WRITE_MESSAGE -> "Write a message";
            case ADD_FOLDER -> "Show folders";
            case BACK_UP_PHOTOS -> "Show photos";
        };
    }
}
