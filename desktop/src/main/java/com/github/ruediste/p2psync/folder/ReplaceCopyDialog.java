package com.github.ruediste.p2psync.folder;

import java.awt.Component;

import javax.swing.JOptionPane;

import com.github.ruediste.p2psync.ui.Theme;

/**
 * Asks whether the copy of a folder may be replaced, see
 * {@link SharedFolderService#needsReplacementConfirmation}.
 */
public final class ReplaceCopyDialog {
    private ReplaceCopyDialog() {
    }

    /** @return whether the user agrees */
    public static boolean confirm(Component parent, String label) {
        Object[] options = { "Replace copy", "Cancel" };
        return JOptionPane.showOptionDialog(parent,
                "<html><b>" + Theme.escape("Replace the copy of \"" + label + "\" on this device?") + "</b><br><br>"
                        + "It contains changes made on this device which no other device has received.<br>"
                        + "<b>They are lost</b> when the current files are downloaded. To keep them, cancel, and<br>"
                        + "save copies of the files on the folders page first.</html>",
                "Replace copy", JOptionPane.DEFAULT_OPTION, JOptionPane.WARNING_MESSAGE, null, options,
                options[1]) == 0;
    }
}
