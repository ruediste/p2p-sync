package com.github.ruediste.p2psync.ui;

import javax.swing.Box;

import com.github.ruediste.p2psync.user.UserActions;

/**
 * Shown while the device has no user: asks whether to create a new user or to
 * import an existing one.
 */
final class SetupPage extends Page {
    static final String NAME = "setup";

    SetupPage(UserActions actions) {
        super(NAME, "Welcome to p2p-sync",
                "This device does not have a user yet. Create a new user, or import the key pair of a user "
                        + "you already use on another device.");
        content.add(Box.createVerticalStrut(4));
        content.add(left(actions.addUserCard("setup-")));
    }

    @Override
    public void refresh() {
    }
}
