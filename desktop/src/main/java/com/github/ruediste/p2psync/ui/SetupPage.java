package com.github.ruediste.p2psync.ui;

import javax.swing.Box;

import com.github.ruediste.p2psync.profile.ProfileActions;

/**
 * Shown while the device has no profile: asks whether to create a new profile or to
 * use the one of another device.
 */
final class SetupPage extends Page {
    static final String NAME = "setup";

    SetupPage(ProfileActions actions, Runnable useExisting) {
        super(NAME, "Welcome to p2p-sync",
                "Exchange messages and folders with others, without a server. Do you already use p2p-sync on another "
                        + "device?");
        content.add(Box.createVerticalStrut(4));
        content.add(left(actions.addProfileCard("setup-", useExisting)));
    }

    @Override
    public void refresh() {
    }
}
