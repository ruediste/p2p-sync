package com.github.ruediste.p2psync.status;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.FormatStyle;
import java.util.List;
import java.util.Locale;

import com.github.ruediste.p2psync.sync.Participant;

/** What is told about the devices of the user. Plain text. */
public final class StatusTexts {
    private StatusTexts() {
    }

    /** @param devices see {@link StatusService#devices} */
    public static String summary(List<Participant> devices) {
        long count = devices.stream().filter(StatusService::hasData).count();
        if (count == 0)
            return "Your data is not available on this computer yet. It is downloaded once another one of your devices "
                    + "is running and can be reached. If there is no other device with your profile anymore, it is lost.";
        if (count == 1)
            return "Your data is only on this computer. It is lost if the computer breaks. " + (devices.size() == 1
                    ? "Add another device to prevent this."
                    : "Keep your other device on, so it can receive the data.");
        return "\u2713 Your data is on " + count + " devices";
    }

    /** Empty if no update is required. */
    public static String update(RequiredUpdate update) {
        return switch (update) {
            case NONE -> "";
            case TO_RECEIVE -> "Update the app to receive further changes. Your changes are still sent to your other "
                    + "devices.";
            case TO_JOIN -> "Update the app on this computer to use your profile.";
        };
    }

    /** Shown instead of a function which requires a later version. Empty if there is nothing to tell. */
    public static String unavailable(VersionAvailability version) {
        return version.available() || version.outdated().isEmpty() ? ""
                : "Available once the app is updated on: " + String.join(", ", version.outdated());
    }

    /** What happens if the version is activated nevertheless. */
    public static String activationConsequence(VersionAvailability version) {
        return "These devices will not receive any changes until the app is updated there: "
                + String.join(", ", version.outdated()) + ". This cannot be undone.";
    }

    public static String state(Participant device) {
        return device.outdated() ? syncState(device) + ". Uses an older version of the app" : syncState(device);
    }

    private static String syncState(Participant device) {
        if (device.local())
            return "This computer";
        if (!StatusService.hasData(device))
            return "Is still receiving your data";
        if (!device.behind())
            return "Up to date";
        return "Was last up to date " + when(device.acknowledgedMillis(), System.currentTimeMillis());
    }

    static String when(long millis, long nowMillis) {
        long minutes = Math.max(0, nowMillis - millis) / 60_000;
        if (minutes < 1)
            return "just now";
        if (minutes < 60)
            return minutes == 1 ? "1 minute ago" : minutes + " minutes ago";
        LocalDate date = Instant.ofEpochMilli(millis).atZone(ZoneId.systemDefault()).toLocalDate();
        LocalDate today = Instant.ofEpochMilli(nowMillis).atZone(ZoneId.systemDefault()).toLocalDate();
        if (date.equals(today))
            return minutes < 120 ? "1 hour ago" : minutes / 60 + " hours ago";
        if (date.equals(today.minusDays(1)))
            return "yesterday";
        if (date.getYear() == today.getYear())
            return "on " + DateTimeFormatter.ofPattern("d MMMM", Locale.ENGLISH).format(date);
        return "on " + DateTimeFormatter.ofLocalizedDate(FormatStyle.LONG).withLocale(Locale.UK).format(date);
    }
}
