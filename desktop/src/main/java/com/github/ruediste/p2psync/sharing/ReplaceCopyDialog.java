package com.github.ruediste.p2psync.sharing;

import java.awt.Component;

import javax.swing.JOptionPane;

import com.github.ruediste.p2psync.ui.Theme;

/**
 * Asks whether the copy of a folder or album may be replaced, see
 * {@link SharedUnitService#needsReplacementConfirmation}.
 */
public final class ReplaceCopyDialog {
    private ReplaceCopyDialog() {
    }

    /** @return whether the user agrees */
    public static boolean confirm(Component parent, SharedUnitType type, String label) {
        String content = type == SharedUnitType.ALBUM ? "photos" : "files";
        String title = "Replace the " + content;
        Object[] options = { title, "Cancel" };
        return JOptionPane.showOptionDialog(parent,
                "<html><b>" + Theme.escape(title + " of \"" + label + "\" on this computer?") + "</b><br><br>"
                        + "They contain changes made on this computer which no other device has received.<br>"
                        + "<b>These are lost</b> when the current " + content + " are downloaded. To keep them, cancel, and<br>"
                        + "save copies of what you need first.</html>",
                title, JOptionPane.DEFAULT_OPTION, JOptionPane.WARNING_MESSAGE, null, options,
                options[1]) == 0;
    }
}
