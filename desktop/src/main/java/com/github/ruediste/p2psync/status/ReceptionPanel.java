package com.github.ruediste.p2psync.status;

import java.awt.Component;

import javax.swing.Box;
import javax.swing.BoxLayout;
import javax.swing.DefaultListCellRenderer;
import javax.swing.JComboBox;
import javax.swing.JComponent;
import javax.swing.JLabel;
import javax.swing.JList;
import javax.swing.JPanel;

import com.github.ruediste.p2psync.identity.ProfileId;
import com.github.ruediste.p2psync.profile.ProfileActions;
import com.github.ruediste.p2psync.ui.Theme;

/**
 * Shows up to when each device of a profile has received the changes of the others, and lets the
 * user choose when to be warned. Must be used on the EDT.
 */
public final class ReceptionPanel extends JPanel {
    private final ProfileActions actions;
    private final ProfileId profile;
    private final JLabel text = Theme.muted("");
    private final JComboBox<Integer> warningDays = new JComboBox<>();
    private boolean updating;

    /** @param suffix of the component names, unique on the page */
    public ReceptionPanel(ProfileActions actions, ProfileId profile, String suffix) {
        this.actions = actions;
        this.profile = profile;
        setOpaque(false);
        setLayout(new BoxLayout(this, BoxLayout.Y_AXIS));
        setAlignmentX(Component.LEFT_ALIGNMENT);
        add(left(Theme.subheading("What the devices have received")));
        add(Box.createVerticalStrut(8));
        text.setName("reception-" + suffix);
        add(left(text));
        add(Box.createVerticalStrut(8));
        warningDays.setName("missingChangesWarning-" + suffix);
        warningDays.setRenderer(new DefaultListCellRenderer() {
            @Override
            public Component getListCellRendererComponent(JList<?> list, Object value, int index, boolean selected,
                    boolean focused) {
                return super.getListCellRendererComponent(list,
                        value == null ? "" : StatusTexts.warningDays((Integer) value), index, selected, focused);
            }
        });
        StatusTexts.WARNING_DAYS.forEach(warningDays::addItem);
        warningDays.setMaximumSize(warningDays.getPreferredSize());
        warningDays.addActionListener(event -> {
            if (!updating && warningDays.getSelectedItem() instanceof Integer days)
                actions.setWarningDays(profile, days);
        });
        add(left(Theme.formField("Warn if a device has been missing changes or photos for",
                ProfileActions.row(warningDays))));
    }

    private static <T extends JComponent> T left(T component) {
        component.setAlignmentX(Component.LEFT_ALIGNMENT);
        return component;
    }

    /** Has to be called regularly. */
    public void refresh() {
        if (actions.device.haltedBy() != null)
            return;
        var overview = actions.device.reception.overview(profile, System.currentTimeMillis());
        setVisible(!overview.devices().isEmpty());
        if (overview.devices().isEmpty() || warningDays.isPopupVisible())
            return;
        text.setText(StatusTexts.receptionDetails(overview));
        updating = true;
        try {
            // another version of the app could offer further values
            if (!contains(overview.warningDays()))
                warningDays.addItem(overview.warningDays());
            warningDays.setSelectedItem(overview.warningDays());
        } finally {
            updating = false;
        }
    }

    private boolean contains(int days) {
        for (int i = 0; i < warningDays.getItemCount(); i++) {
            if (warningDays.getItemAt(i) == days)
                return true;
        }
        return false;
    }
}
