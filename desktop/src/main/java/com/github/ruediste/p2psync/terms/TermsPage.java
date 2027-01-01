package com.github.ruediste.p2psync.terms;

import java.awt.BorderLayout;
import java.awt.Dimension;

import javax.swing.JButton;
import javax.swing.JOptionPane;
import javax.swing.JPanel;
import javax.swing.JScrollPane;
import javax.swing.JTextArea;
import javax.swing.border.EmptyBorder;

import com.github.ruediste.p2psync.profile.ProfileActions;
import com.github.ruediste.p2psync.ui.Page;
import com.github.ruediste.p2psync.ui.Theme;

/** Shown until the user has accepted the terms of use. Nothing else can be used before. */
public final class TermsPage extends Page {
    public static final String NAME = "terms";

    /** @param accepted called after the user has accepted the terms */
    public TermsPage(ProfileActions actions, Runnable accepted) {
        super(NAME, "Terms of use", actions.device.terms.isChanged()
                ? "The terms of use have changed. Please read and accept them to continue."
                : "Please read and accept the terms of use to continue.", true);
        JButton accept = Theme.primaryButton("Accept");
        accept.setName("acceptTerms");
        accept.addActionListener(event -> {
            try {
                actions.device.terms.accept();
                accepted.run();
            } catch (RuntimeException error) {
                actions.reportError("Could not save that you have accepted the terms", error);
            }
        });
        JPanel panel = new JPanel(new BorderLayout(0, 12));
        panel.setOpaque(false);
        panel.add(textPane(LegalTexts.TERMS), BorderLayout.CENTER);
        panel.add(ProfileActions.row(accept), BorderLayout.SOUTH);
        content.add(left(panel));
    }

    @Override
    public void refresh() {
        // the text does not change
    }

    private static JScrollPane textPane(LegalTexts text) {
        JTextArea area = Theme.textArea(20, 60);
        area.setName("legalText");
        area.setEditable(false);
        area.setBorder(new EmptyBorder(12, 14, 12, 14));
        area.setText(text.text());
        area.setCaretPosition(0);
        return Theme.scroll(area);
    }

    /** The buttons for reading the texts later. */
    public static JPanel links(ProfileActions actions) {
        return ProfileActions.row(link(actions, "showTerms", "Terms of use", LegalTexts.TERMS),
                link(actions, "showPrivacyPolicy", "Privacy policy", LegalTexts.PRIVACY_POLICY));
    }

    private static JButton link(ProfileActions actions, String name, String title, LegalTexts text) {
        JButton button = Theme.secondaryButton(title);
        button.setName(name);
        button.addActionListener(event -> {
            JScrollPane pane = textPane(text);
            pane.setPreferredSize(new Dimension(620, 420));
            JOptionPane.showMessageDialog(actions.frame(), pane, title, JOptionPane.PLAIN_MESSAGE);
        });
        return button;
    }
}
