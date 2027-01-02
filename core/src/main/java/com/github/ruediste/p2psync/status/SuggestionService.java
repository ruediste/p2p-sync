package com.github.ruediste.p2psync.status;

import java.util.ArrayList;
import java.util.List;

import com.github.ruediste.p2psync.device.Device;
import com.github.ruediste.p2psync.identity.ProfileId;
import com.github.ruediste.p2psync.photo.PhotoSyncUnit;
import com.github.ruediste.p2psync.profile.ProfileSyncUnit;

/** Suggests the next steps on the start page, see the UX concept. */
public final class SuggestionService {
    private final Device device;

    public SuggestionService(Device device) {
        this.device = device;
    }

    /**
     * What has not been done yet, the most important one first. Only that one once there is a
     * conversation. Empty if the data of the profile is not available on this device yet, or the
     * user has hidden the suggestions.
     */
    public List<Suggestion> suggestions(ProfileId profile) {
        return device.read(() -> {
            if (!device.hasProfileSyncUnit(profile) || device.areSuggestionsHidden(profile))
                return List.of();
            var unit = device.profileSyncUnit(profile);
            // at most one of them is with oneself
            boolean hasConversation = unit.messages.conversations(null, 2).stream()
                    .anyMatch(conversation -> !conversation.person().equals(profile));
            var result = missing(unit, hasConversation);
            return hasConversation && result.size() > 1 ? List.of(result.get(0)) : List.copyOf(result);
        });
    }

    private List<Suggestion> missing(ProfileSyncUnit unit, boolean hasConversation) {
        var result = new ArrayList<Suggestion>();
        if (device.status.devices(unit.owner).size() == 1)
            result.add(Suggestion.ADD_DEVICE);
        if (!hasConversation)
            result.add(unit.contacts.list().stream().anyMatch(contact -> contact.profileId() != null)
                    ? Suggestion.WRITE_MESSAGE : Suggestion.ADD_CONTACT);
        if (unit.folders.list().isEmpty())
            result.add(Suggestion.ADD_FOLDER);
        PhotoSyncUnit library = device.findLibrary(unit.owner);
        if (library != null && library.photos.timeline(null, 1).isEmpty()
                && !device.photos.settings(unit.owner).backup())
            result.add(Suggestion.BACK_UP_PHOTOS);
        return result;
    }

    /**
     * Does not show suggestions anymore for this profile on this device. The warning about a
     * single device remains, see {@link StatusService#hint}.
     */
    public void hide(ProfileId profile) {
        device.modify(() -> device.markSuggestionsHidden(profile));
    }
}
