package com.github.ruediste.p2psync.adddevice;

import com.github.ruediste.p2psync.proto.AddDevice.AddDeviceEndProto;

/** Why a device could not be added. Applies to both devices. */
public enum AddDeviceProblem {
    CANCELED("It was canceled on the other device."),
    EXPIRED("The PIN has expired."),
    TOO_MANY_ENTRIES("A wrong PIN was entered too often."),
    NOT_WAITING("The other device is not waiting anymore."),
    CONNECTION_LOST("The connection to the other device was lost."),
    INVALID("The other device could not be verified."),
    NOT_IMPORTED("The profile could not be saved on the new device. It might be there already.");

    /** For the user. */
    public final String text;

    AddDeviceProblem(String text) {
        this.text = text;
    }

    static AddDeviceProblem of(AddDeviceEndProto reason) {
        return switch (reason) {
            case CANCELED -> CANCELED;
            case EXPIRED -> EXPIRED;
            case TOO_MANY_ENTRIES -> TOO_MANY_ENTRIES;
            case NOT_WAITING -> NOT_WAITING;
            case NOT_IMPORTED -> NOT_IMPORTED;
            default -> INVALID;
        };
    }
}
