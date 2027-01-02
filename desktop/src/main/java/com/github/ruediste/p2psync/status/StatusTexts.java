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

import com.github.ruediste.p2psync.photo.MissingPhotos;
import com.github.ruediste.p2psync.reception.ReceptionOverview;
import com.github.ruediste.p2psync.reception.ReceptionWarning;
import com.github.ruediste.p2psync.status.OtherDevices.OtherDevice;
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
            // told by the summary
            case SINGLE_DEVICE -> "";
        };
    }

    /**
     * Whether there are other devices with a unit, and whether they can be reached.
     *
     * @param type of the unit, such as "profile"
     */
    public static String otherDevices(OtherDevices others, String type) {
        var failing = others.failingDevices();
        String problem = failing.isEmpty() ? "Synchronizing with the other device does not work."
                : "Synchronizing with " + names(failing, "other device") + " does not work."
                        + (failing.stream().anyMatch(other -> other.owner() == null)
                                ? " \"My devices\" shows the reason." : "");
        return switch (others.state()) {
            case SINGLE_DEVICE -> "There is no other device with this " + type + ". If this computer breaks, it is lost.";
            case ONLY_HERE -> "Only on this computer, not on your other devices.";
            case UNKNOWN -> "No other device with this " + type + " can be found at the moment.";
            case NO_NETWORK -> "Not connected to the network.";
            case NOT_REACHABLE -> notReachable(others.devices(), "of the " + others.devices().size() + " other devices");
            case FAILING -> problem;
            case CONNECTED -> "Connected to " + (OtherDevices.canBeNamed(others.connectedDevices())
                    ? names(others.connectedDevices(), "") : count(others.connected(), "other device")) + "."
                    + (failing.isEmpty() ? "" : " " + problem);
        };
    }

    private static String notReachable(List<OtherDevice> devices, String many) {
        if (devices.size() == 1)
            return name(devices.getFirst()) + " cannot be reached at the moment. It could be switched off or in another "
                    + "network.";
        return "None " + many + " can be reached at the moment"
                + (OtherDevices.canBeNamed(devices) ? ": " + names(devices, "") : "") + ".";
    }

    /** The result of "Sync now". */
    public static String syncNow(SyncRequest request) {
        var own = request.own();
        var requested = request.requested();
        String others = request.others() == 0 ? ""
                : "Synchronizing with " + count(request.others(), "device") + " of other people.";
        if (!requested.isEmpty())
            return "Synchronizing with " + names(requested, "device") + ".";
        return switch (own.state()) {
            case SINGLE_DEVICE, ONLY_HERE -> others.isEmpty() ? "You have no other device yet." : others;
            case NO_NETWORK -> "This computer is not connected to the network.";
            case UNKNOWN -> "No other device with your profile can be found at the moment.";
            case NOT_REACHABLE -> (notReachable(own.devices(), "of your other devices") + " " + others).strip();
            case FAILING, CONNECTED -> "Synchronizing with " + count(Math.max(1, own.connected()), "device") + ".";
        };
    }

    /** The names, or how many there are. */
    private static String names(List<OtherDevice> devices, String unit) {
        return !OtherDevices.canBeNamed(devices) ? count(devices.size(), unit)
                : devices.stream().map(StatusTexts::name).collect(Collectors.joining(", "));
    }

    private static String name(OtherDevice other) {
        return "\"" + other.device().name() + "\"" + (other.owner() == null ? "" : " of " + other.owner().text());
    }

    private static String count(int count, String unit) {
        return count + " " + unit + (count == 1 ? "" : "s");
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

    /** The reason is shown in the list of devices. */
    static String failing(StatusHint.SyncFailing failing) {
        return "Synchronizing with \"" + failing.device() + "\" does not work.";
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

    public static String state(SyncOverview.DeviceSync sync) {
        var device = sync.device();
        var parts = new ArrayList<String>();
        if (device.local())
            parts.add("This computer");
        if (!StatusService.hasData(device))
            parts.add("Is still receiving your data");
        else if (sync.reception() != null && sync.reception().lastUpdated() != null)
            parts.add("Last updated " + when(sync.reception().lastUpdated()));
        if (device.outdated())
            parts.add("Uses an older version of the app");
        return String.join(". ", parts);
    }

    /** Something has been missing for too long. */
    public static String warning(ReceptionWarning warning) {
        return switch (warning) {
            case ReceptionWarning.OutdatedDevice outdated ->
                "\"" + outdated.device() + "\" was last up to date " + when(outdated.since()) + ".";
            case ReceptionWarning.MissingChanges missing ->
                deviceName(missing.device(), missing.local()) + " has not received changes from \"" + missing.author()
                        + "\" since " + date(missing.since()) + ".";
            case ReceptionWarning.MissingFiles missing ->
                deviceName(missing.device(), missing.local()) + " has been missing " + photoCount(missing.files())
                        + " since " + date(missing.since()) + ". " + reason(missing.reason());
        };
    }

    private static String deviceName(String name, boolean local) {
        return local ? "This computer" : "\"" + name + "\"";
    }

    private static String reason(MissingPhotos.Reason reason) {
        return switch (reason) {
            case NO_SPACE -> "There is no space left.";
            case NOT_AVAILABLE -> "None of your devices has them anymore.";
            case NOT_TRANSFERRED -> "They have not been transferred yet.";
        };
    }

    private static String photoCount(int count) {
        return count == 1 ? "1 photo" : String.format(Locale.ENGLISH, "%,d photos", count);
    }

    /** The photos which are not where they belong. Empty if there are none. */
    public static String photos(MissingPhotos photos) {
        if (photos == null || photos.files() == 0 && photos.waiting() == 0)
            return "";
        var parts = new ArrayList<String>();
        if (photos.files() > 0)
            parts.add("Is missing " + photoCount(photos.files()) + " (" + Theme.size(photos.bytes()) + "). "
                    + reason(photos.reason()));
        if (photos.waiting() > 0)
            parts.add(photoCount(photos.waiting()) + " (" + Theme.size(photos.waitingBytes())
                    + ") waiting to be passed on.");
        // what other devices store is only known up to their last changes
        if (photos.asOf() != null && System.currentTimeMillis() - photos.asOf().toEpochMilli() > 60_000)
            parts.add("As of " + when(photos.asOf()) + ".");
        return String.join(" ", parts);
    }

    /** The choices after how many days to warn. */
    static final List<Integer> WARNING_DAYS = List.of(1, 3, 7, 14, 30, 0);

    static String warningDays(int days) {
        return switch (days) {
            case 0 -> "Never warn";
            case 1 -> "1 day";
            case 7 -> "1 week";
            case 14 -> "2 weeks";
            case 30 -> "1 month";
            default -> days + " days";
        };
    }

    /** HTML with everything which is known about what the devices have received. */
    static String receptionDetails(ReceptionOverview overview) {
        var text = new StringBuilder("<html><div>");
        for (var receiver : overview.devices()) {
            text.append("<b>").append(Theme.escape(receiver.name())).append("</b>")
                    .append(receiver.local() ? " (this computer)" : "").append("<br>");
            if (receiver.authors().isEmpty())
                text.append("There is no other device.<br>");
            for (var author : receiver.authors()) {
                text.append("Has the changes of ").append(Theme.escape(author.name())).append(author.until() == null
                        ? ": not known yet" : " up to " + dateTime(author.until())).append("<br>");
                for (var unit : author.units())
                    text.append("&nbsp;&nbsp;&nbsp;&nbsp;").append(Theme.escape(unit(unit))).append(": ")
                            .append(unit.until() == null ? "not received yet" : dateTime(unit.until())).append("<br>");
            }
        }
        return text.append("</div></html>").toString();
    }

    private static String unit(ReceptionOverview.UnitReception unit) {
        return switch (unit.type()) {
            case PROFILE -> "Messages and contacts";
            case PHOTO_LIBRARY -> "List of photos";
            case SHARED_FOLDER -> "Folder \"" + unit.label() + "\"";
            case PHOTO_ALBUM -> "Album \"" + unit.label() + "\"";
        };
    }

    private static String dateTime(Instant time) {
        return DateTimeFormatter.ofLocalizedDateTime(FormatStyle.MEDIUM).format(time.atZone(ZoneId.systemDefault()));
    }

    private static String date(Instant time) {
        var date = time.atZone(ZoneId.systemDefault()).toLocalDate();
        return DateTimeFormatter.ofPattern(date.getYear() == LocalDate.now().getYear() ? "d MMMM" : "d MMMM yyyy",
                Locale.ENGLISH).format(date);
    }

    private static String when(Instant time) {
        return when(time.toEpochMilli(), System.currentTimeMillis());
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
