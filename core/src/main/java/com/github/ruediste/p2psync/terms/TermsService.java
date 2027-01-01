package com.github.ruediste.p2psync.terms;

import com.github.ruediste.p2psync.device.Device;

/**
 * Whether the user has accepted the terms of use on this device. The apps ask for it
 * before a profile can be created or imported, and again after a substantial change.
 */
public final class TermsService {
    /** Has to be increased if {@code web/terms.md} is changed substantially. */
    public static final int VERSION = 1;

    private final Device device;
    private final int version;

    public TermsService(Device device) {
        this(device, VERSION);
    }

    TermsService(Device device, int version) {
        this.device = device;
        this.version = version;
    }

    public boolean isAccepted() {
        return acceptedVersion() >= version;
    }

    /** Whether the user has accepted an earlier version, but not the current one. */
    public boolean isChanged() {
        return !isAccepted() && acceptedVersion() > 0;
    }

    private int acceptedVersion() {
        return device.read(device::acceptedTerms);
    }

    public void accept() {
        device.modify(() -> device.setAcceptedTerms(version));
    }
}
