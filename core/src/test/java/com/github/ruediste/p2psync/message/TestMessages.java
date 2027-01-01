package com.github.ruediste.p2psync.message;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;

import com.github.ruediste.p2psync.device.Device;
import com.github.ruediste.p2psync.identity.FullGuid;
import com.github.ruediste.p2psync.identity.ProfileId;
import com.github.ruediste.p2psync.message.Message.InviteAttachment;
import com.github.ruediste.p2psync.message.MessageTimeKeys.OutgoingKey;
import com.github.ruediste.p2psync.profile.ProfileSyncUnit;
import com.github.ruediste.p2psync.proto.Message.MessageProto;
import com.github.ruediste.p2psync.sharing.SharedUnitInvitation;
import com.github.ruediste.p2psync.sharing.SharedUnitRole;
import com.github.ruediste.p2psync.sharing.SharedUnitType;

/**
 * Sends messages in tests the same way as the UI does: by creating and sending
 * a draft.
 */
public final class TestMessages {
    private TestMessages() {
    }

    /** An invitation to a folder which does not exist. */
    public static InviteAttachment invite(String label) {
        var profile = ProfileId.fromBytes(new byte[ProfileId.LENGTH]);
        return new InviteAttachment(
                new SharedUnitInvitation(ProfileSyncUnit.syncUnitId(profile), label, SharedUnitRole.EDITOR,
                        Set.of(profile), SharedUnitType.FOLDER));
    }

    public static Message send(Device device, ProfileId sender, ProfileId recipient, String text) {
        return send(device, sender, recipient, text, List.of());
    }

    public static Message send(Device device, ProfileId sender, ProfileId recipient, String text, List<Path> files,
            InviteAttachment... invites) {
        FullGuid draftId = device.drafts.create(sender, recipient, text);
        for (Path file : files)
            device.drafts.addFile(sender, draftId, file);
        for (InviteAttachment invite : invites)
            device.modify(() -> device.profileSyncUnit(sender).messages.drafts.addAttachment(draftId, invite));
        return send(device, sender, draftId);
    }

    /** Sends a draft which is expected to be valid. */
    public static Message send(Device device, ProfileId sender, FullGuid draftId) {
        return assertInstanceOf(SendResult.Sent.class, device.messages.sendDraft(sender, draftId)).message();
    }

    /** The messages to be delivered, latest first, page by page. */
    public static List<Message> outbox(MessageStore store, MessageCursor before, int limit) {
        return MessageStore.page(OutgoingKey.of(before, store.shortParticipantIds), limit, store.outbox::lowerKey,
                key -> MessageStore.load(store.outbox, key));
    }

    /** The messages which have been delivered or rejected, latest first, page by page. */
    public static List<SentMessage> sent(MessageStore store, MessageCursor before, int limit) {
        return MessageStore.page(OutgoingKey.of(before, store.shortParticipantIds), limit, store.sent::lowerKey,
                key -> {
                    MessageProto object = store.sent.readObject(key);
                    Message message = MessageStore.load(store.sent, key, object);
                    return new SentMessage(message, object.hasReceipt()
                            ? MessageReceipt.parse(object.getReceipt()).receivedAtMillis()
                            : message.sentAtMillis());
                });
    }

    /** All drafts, the one changed last first. */
    public static List<Draft> drafts(MessageStore store) {
        var result = new ArrayList<Draft>();
        store.drafts.byRecipient.forEach((key, value) -> result
                .add(store.drafts.get(key.id())));
        // reversed first, as sorting keeps the order of the same time
        Collections.reverse(result);
        result.sort(Comparator.comparingLong(Draft::changedAtMillis).reversed());
        return result;
    }

    /**
     * Compares the conversations, read page by page, with the messages and drafts they
     * have to consist of.
     */
    public static void checkConversations(MessageStore store) {
        var expected = new HashMap<ProfileId, TreeSet<String>>();
        var unread = new HashMap<ProfileId, Integer>();
        for (Message message : outbox(store, null, Integer.MAX_VALUE))
            expected.computeIfAbsent(message.recipient(), person -> new TreeSet<>())
                    .add("WAITING " + message.sentAtMillis() + " " + message.key());
        for (SentMessage sent : sent(store, null, Integer.MAX_VALUE))
            expected.computeIfAbsent(sent.message().recipient(), person -> new TreeSet<>())
                    .add(store.outgoingState(sent.message().key()) + " " + sent.message().sentAtMillis() + " " + sent.message().key());
        for (InboxMessage received : store.inbox(null, Integer.MAX_VALUE)) {
            expected.computeIfAbsent(received.message().sender(), person -> new TreeSet<>())
                    .add((received.read() ? "READ " : "UNREAD ") + received.receivedAtMillis() + " "
                            + received.message().key());
            if (!received.read())
                unread.merge(received.message().sender(), 1, Integer::sum);
        }
        for (Draft draft : drafts(store))
            expected.computeIfAbsent(draft.recipient(), person -> new TreeSet<>());

        var actual = new HashMap<ProfileId, TreeSet<String>>();
        long previousMillis = Long.MAX_VALUE;
        List<Conversation> page = store.conversations(null, 2);
        while (!page.isEmpty()) {
            for (Conversation conversation : page) {
                assertTrue(conversation.latestMillis() <= previousMillis);
                previousMillis = conversation.latestMillis();
                assertEquals(unread.getOrDefault(conversation.person(), 0), conversation.unreadCount());
                assertEquals(store.drafts.latest(conversation.person()), conversation.draft());
                var messages = new TreeSet<String>();
                ConversationMessage last = null;
                List<ConversationMessage> messagePage = store.messages(conversation.person(), null, 2);
                assertEquals(messagePage.isEmpty() ? null : messagePage.get(0), conversation.latest());
                assertEquals(Math.max(messagePage.isEmpty() ? Long.MIN_VALUE : messagePage.get(0).timeMillis(),
                        conversation.draft() == null ? Long.MIN_VALUE : conversation.draft().changedAtMillis()),
                        conversation.latestMillis());
                while (!messagePage.isEmpty()) {
                    for (ConversationMessage message : messagePage) {
                        assertTrue(last == null || message.timeMillis() <= last.timeMillis());
                        last = message;
                        messages.add(message.state() + " " + message.timeMillis() + " " + message.key());
                    }
                    messagePage = store.messages(conversation.person(), last, 2);
                }
                actual.put(conversation.person(), messages);
            }
            page = store.conversations(page.get(page.size() - 1), 2);
        }
        assertEquals(expected, actual);
    }
}
