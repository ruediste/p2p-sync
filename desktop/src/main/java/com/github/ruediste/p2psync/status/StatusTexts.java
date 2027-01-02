package com.github.ruediste.p2psync.status;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.FormatStyle;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.stream.Collectors;

import com.github.ruediste.p2psync.sync.Participant;
import com.github.ruediste.p2psync.sync.SyncProblem;
import com.github.ruediste.p2psync.ui.Theme;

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

    /** What is happening at the moment. Several lines if there are several transfers. */
    public static String overview(SyncOverview overview) {
        return switch (overview.state()) {
            case UPDATE_REQUIRED -> "An update of the app is required to synchronize everything";
            case SYNCHRONIZING -> overview.transfers().stream().map(StatusTexts::transfer)
                    .collect(Collectors.joining("\n"));
            case PROBLEM -> "Synchronizing does not work with all of your devices";
            case CONNECTED -> "Connected to " + devices(overview.connectedDevices());
            case NOT_CONNECTED -> "Not connected to any of your devices" + (overview.lastSynchronized() == null ? ""
                    : ". Last synchronized " + when(overview.lastSynchronized().toEpochMilli(),
                            System.currentTimeMillis()));
        };
    }

    private static String devices(long count) {
        return count == 1 ? "1 device" : count + " devices";
    }

    private static String transfer(SyncOverview.Transfer transfer) {
        return "Synchronizing " + (transfer.type() == null ? "photos" : switch (transfer.type()) {
            case PROFILE -> "messages and contacts";
            case SHARED_FOLDER -> "a folder";
            case PHOTO_LIBRARY -> "the list of photos";
            case PHOTO_ALBUM -> "an album";
        }) + " with " + transfer.deviceName() + ": " + Theme.size(transfer.bytes());
    }

    /** What is wrong, what the user can do, and when it is tried again. */
    public static String problem(SyncProblem problem) {
        String text = switch (problem.kind()) {
            case UNREACHABLE -> "Has been found in the network, but cannot be reached. Check whether a firewall blocks "
                    + "the connection, or start the app there again.";
            case TRANSFER_FAILED -> problem.photoFiles() ? "Receiving photos was interrupted."
                    : "Synchronizing was interrupted.";
            case INVALID_DATA -> "Sent data which cannot be used. Update the app on both devices.";
            case NOT_ACCEPTED -> "Did not accept this computer as one of your devices.";
            case MISSING_CHANGES -> "Does not have all changes which are missing here. They have to come from another "
                    + "one of your devices.";
            case THIS_DEVICE_REMOVED -> "This computer has been removed from your devices there.";
            case OTHER_DEVICE_REMOVED -> "Has been removed from your devices.";
            case NO_ACCESS -> "You do not have access to all of its data anymore.";
        };
        text += " Since " + time(problem.since()) + ".";
        return problem.nextAttempt() == null ? text
                : text + " Next attempt at " + time(problem.nextAttempt()) + ".";
    }

    private static String time(Instant time) {
        var local = time.atZone(ZoneId.systemDefault());
        String result = DateTimeFormatter.ofPattern("HH:mm").format(local);
        return local.toLocalDate().equals(LocalDate.now()) ? result
                : DateTimeFormatter.ofPattern("d MMMM, HH:mm", Locale.ENGLISH).format(local);
    }

    /** The connections to others, and problems with unknown devices. Empty if there are none. */
    public static String others(SyncOverview overview) {
        var lines = new ArrayList<String>();
        var connected = new ArrayList<>(overview.others());
        if (overview.unknown() > 0)
            connected.add(overview.unknown() == 1 ? "1 unknown device" : overview.unknown() + " unknown devices");
        if (!connected.isEmpty())
            lines.add("Also connected to: " + String.join(", ", connected));
        for (var problem : overview.unknownProblems())
            lines.add("Unknown device: " + problem(problem) + " " + problem.details());
        for (var other : overview.devices()) {
            if (other.problem() != null)
                lines.add(other.device().name() + ": " + other.problem().details());
        }
        return String.join("\n", lines);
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
