package com.github.ruediste.p2psync.message;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.function.Predicate;

import com.github.ruediste.p2psync.identity.ProfileId;
import com.github.ruediste.p2psync.message.MessageTimeKeys.ConversationMessageKey;
import com.github.ruediste.p2psync.message.MessageTimeKeys.ConversationTimeKey;
import com.github.ruediste.p2psync.profile.ProfileNames;
import com.github.ruediste.p2psync.proto.Message.ConversationProto;
import com.github.ruediste.p2psync.storage.BTree;
import com.github.ruediste.p2psync.storage.BTreeConfig;
import com.github.ruediste.p2psync.storage.DataStorage;
import com.github.ruediste.p2psync.storage.DataStorage.Area;
import com.github.ruediste.p2psync.storage.SlotBlock;
import com.github.ruediste.p2psync.storage.SlotBlock.RefSlot;
import com.github.ruediste.p2psync.sync.StateCheck;
import com.google.protobuf.Empty;

/**
 * Lists the messages of the {@link MessageStore} by the person they are exchanged
 * with. There is a conversation with each person for whom there is a message or a
 * draft. Has to be told about each change.
 */
final class ConversationStore {
    static final BTreeConfig<ConversationMessageKey, Empty> MESSAGES_CONFIG = BTreeConfig.create(Area.META,
            ConversationMessageKey.KEY_TYPE, Empty.parser());
    static final BTreeConfig<ProfileId, ConversationProto> CONVERSATIONS_CONFIG = BTreeConfig.create(Area.META,
            ProfileId.KEY_TYPE, ConversationProto.parser());
    static final BTreeConfig<ConversationTimeKey, Empty> TIMES_CONFIG = BTreeConfig.create(Area.META,
            ConversationTimeKey.KEY_TYPE, Empty.parser());

    /** The slots of a block referencing the conversations. */
    static final class Slots {
        private final RefSlot messages;
        private final RefSlot conversations;
        private final RefSlot times;

        Slots(SlotBlock<?> block) {
            messages = block.refSlot(MESSAGES_CONFIG);
            conversations = block.refSlot(CONVERSATIONS_CONFIG);
            times = block.refSlot(TIMES_CONFIG);
        }
    }

    private final DraftStore drafts;
    /** All messages, by person and time. */
    private final BTree<ConversationMessageKey, Empty> messages;
    private final BTree<ProfileId, ConversationProto> conversations;
    /** The conversations by the time of the latest message or draft. */
    private final BTree<ConversationTimeKey, Empty> times;

    ConversationStore(DataStorage storage, DraftStore drafts) {
        this.drafts = drafts;
        messages = new BTree<>(storage, MESSAGES_CONFIG, 0);
        conversations = new BTree<>(storage, CONVERSATIONS_CONFIG, 0);
        times = new BTree<>(storage, TIMES_CONFIG, 0);
    }

    void load(Slots slots) {
        messages.rootOffset = slots.messages.blockOffset;
        conversations.rootOffset = slots.conversations.blockOffset;
        times.rootOffset = slots.times.blockOffset;
    }

    void save(Slots slots) {
        slots.messages.blockOffset = messages.rootOffset;
        slots.conversations.blockOffset = conversations.rootOffset;
        slots.times.blockOffset = times.rootOffset;
    }

    /**
     * See {@link com.github.ruediste.p2psync.profile.ProfileSyncUnit#addChecks}.
     *
     * @param isValid whether the message exists, and belongs to the conversation at the
     *                given time
     */
    void addChecks(List<StateCheck<?>> checks, Predicate<ConversationMessageKey> isValid) {
        checks.add(new StateCheck<>(messages, key -> isValid.test(key) && conversations.contains(key.person())));
        checks.add(new StateCheck<>(conversations, person -> {
            long latest = conversations.get(person).getLatestMillis();
            Long expected = latestMillis(person);
            return expected != null && latest == expected && times.contains(new ConversationTimeKey(latest, person));
        }));
        checks.add(new StateCheck<>(times, key -> {
            ConversationProto conversation = conversations.get(key.person());
            return conversation != null && conversation.getLatestMillis() == key.latestMillis();
        }));
    }

    boolean contains(ConversationMessageKey key) {
        return messages.contains(key);
    }

    /** Replaces the numbers of unread messages which are not correct. */
    void restoreUnreadCounts(HashMap<ProfileId, Integer> unread) {
        var wrong = new HashMap<ProfileId, ConversationProto>();
        conversations.forEach((person, conversation) -> {
            int count = unread.getOrDefault(person, 0);
            if (conversation.getUnreadCount() != count)
                wrong.put(person, conversation.toBuilder().setUnreadCount(count).build());
        });
        wrong.forEach(conversations::put);
    }

    // ------------------------------------------------------------------
    // Reading
    // ------------------------------------------------------------------

    /** The conversation before the given one in the list, latest first. */
    ConversationTimeKey next(ConversationTimeKey key) {
        var entry = key == null ? times.lastEntry() : times.lowerEntry(key);
        return entry == null ? null : entry.key;
    }

    int unreadCount(ProfileId person) {
        ConversationProto conversation = conversations.get(person);
        return conversation == null ? 0 : conversation.getUnreadCount();
    }

    /** See {@link MessageStore#sentName}. */
    String sentName(ProfileId person) {
        ConversationProto conversation = conversations.get(person);
        return conversation == null ? "" : ProfileNames.clean(conversation.getSenderName());
    }

    /**
     * The keys of the messages exchanged with a person, latest first.
     *
     * @param before {@code null} to start with the latest
     */
    List<ConversationMessageKey> messages(ProfileId person, ConversationMessageKey before, int limit) {
        var result = new ArrayList<ConversationMessageKey>();
        var entry = messages.lowerEntry(before == null ? ConversationMessageKey.last(person) : before);
        while (entry != null && entry.key.person().equals(person) && result.size() < limit) {
            result.add(entry.key);
            entry = messages.lowerEntry(entry.key);
        }
        return result;
    }

    // ------------------------------------------------------------------
    // Changes
    // ------------------------------------------------------------------

    void sent(ConversationMessageKey key) {
        messages.put(key, Empty.getDefaultInstance());
        refresh(key.person());
    }

    /** @param senderName see {@link Message#senderName()} */
    void received(ConversationMessageKey key, String senderName) {
        messages.put(key, Empty.getDefaultInstance());
        refresh(key.person());
        var conversation = conversations.get(key.person()).toBuilder();
        conversation.setUnreadCount(conversation.getUnreadCount() + 1);
        if (!senderName.isBlank())
            conversation.setSenderName(senderName);
        conversations.put(key.person(), conversation.build());
    }

    void markedRead(ProfileId person) {
        ConversationProto conversation = conversations.get(person);
        conversations.put(person, conversation.toBuilder().setUnreadCount(conversation.getUnreadCount() - 1).build());
    }

    void deleted(ConversationMessageKey key, boolean wasUnread) {
        if (wasUnread)
            markedRead(key.person());
        messages.remove(key);
        refresh(key.person());
    }

    /**
     * Updates the time, and creates or removes the conversation if necessary. Has to be
     * called after the drafts for the person have changed.
     */
    void refresh(ProfileId person) {
        ConversationProto existing = conversations.get(person);
        Long latest = latestMillis(person);
        if (existing != null) {
            if (latest != null && latest == existing.getLatestMillis())
                return;
            times.remove(new ConversationTimeKey(existing.getLatestMillis(), person));
        }
        if (latest == null) {
            if (existing != null)
                conversations.remove(person);
            return;
        }
        conversations.put(person, (existing == null ? ConversationProto.newBuilder() : existing.toBuilder())
                .setLatestMillis(latest).build());
        times.put(new ConversationTimeKey(latest, person), Empty.getDefaultInstance());
    }

    /** {@code null} if there is neither a message nor a draft. */
    private Long latestMillis(ProfileId person) {
        var latest = messages(person, null, 1);
        Long draft = drafts.latestChange(person);
        if (latest.isEmpty())
            return draft;
        long message = latest.get(0).timeMillis();
        return draft == null ? message : Math.max(message, draft);
    }
}
