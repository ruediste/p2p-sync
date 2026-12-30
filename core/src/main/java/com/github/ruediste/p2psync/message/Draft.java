package com.github.ruediste.p2psync.message;

import java.util.List;
import java.util.Objects;

import com.github.ruediste.p2psync.identity.FullGuid;
import com.github.ruediste.p2psync.identity.ProfileId;
import com.github.ruediste.p2psync.message.Message.Attachment;
import com.github.ruediste.p2psync.sync.DataPart;

/**
 * A message which has not been sent yet, see {@code doc/messages.md}. The whole
 * text is read using {@link DraftService#text}.
 *
 * @param id              becomes the id of the message
 * @param recipient       {@code null} if there is none yet
 * @param changedAtMillis wall clock time of the last change
 * @param text            describes the text
 * @param textPreview     the beginning of the text
 */
public record Draft(FullGuid id, ProfileId recipient, long changedAtMillis, DataPart text, String textPreview,
        List<DraftAttachment> attachments) {

    /**
     * @param id      identifies the attachment within the sync unit
     * @param content files are numbered as they will be in the message
     */
    public record DraftAttachment(FullGuid id, Attachment content) {
    }

    public Draft {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(text, "text");
        Objects.requireNonNull(textPreview, "textPreview");
        attachments = List.copyOf(attachments);
    }
}
