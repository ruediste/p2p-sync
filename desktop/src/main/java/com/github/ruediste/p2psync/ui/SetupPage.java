package com.github.ruediste.p2psync.ui;

import javax.swing.Box;

import com.github.ruediste.p2psync.profile.ProfileActions;

/**
 * Shown while the device has no profile: asks whether to create a new profile or to
 * import an existing one.
 */
final class SetupPage extends Page {
    static final String NAME = "setup";

    SetupPage(ProfileActions actions) {
        super(NAME, "Welcome to p2p-sync",
                "This device does not have a profile yet. Create a new profile, or import the access key of a profile "
                        + "you already use on another device.");
        content.add(Box.createVerticalStrut(4));
        content.add(left(actions.addProfileCard("setup-")));
    }

    @Override
    public void refresh() {
    }
}
