package com.github.ruediste.p2psync.storage;

import java.nio.ByteBuffer;
import java.util.HexFormat;
import java.util.List;

import com.github.ruediste.p2psync.storage.SlotBlock.RefSlot;

/** Gives tests in other packages access to the slots of a block. */
public final class TestSlotBlocks {
    private TestSlotBlocks() {
    }

    /** The serialized values of all slots which are not references, in order. */
    public static List<String> plainValues(SlotBlock<?> block) {
        return block.slots.stream().filter(slot -> !(slot instanceof RefSlot)).map(slot -> {
            var buffer = ByteBuffer.allocate(slot.serializedSize());
            slot.serialize(buffer);
            return HexFormat.of().formatHex(buffer.array());
        }).toList();
    }
}
