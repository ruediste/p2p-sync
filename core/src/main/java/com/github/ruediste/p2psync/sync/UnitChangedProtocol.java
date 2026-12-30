package com.github.ruediste.p2psync.sync;

import java.util.Map;

import com.github.ruediste.p2psync.device.RequestProtocol;
import com.github.ruediste.p2psync.identity.FullGuid;
import com.github.ruediste.p2psync.identity.ParticipantId;
import com.github.ruediste.p2psync.libp2p.core.Connection;
import com.github.ruediste.p2psync.libp2p.core.P2PStream;
import com.github.ruediste.p2psync.proto.Sync.UnitChangedProto;
import com.github.ruediste.p2psync.proto.Sync.UnitChangedResponseProto;

/**
 * The protocol notifying another device that a sync unit has changed, see
 * {@code doc/core-concepts.md}. This is only a hint: the operations are
 * retrieved by the notified device using the {@link SyncProtocol}.
 */
public final class UnitChangedProtocol extends RequestProtocol<UnitChangedProto> {
    public static final String PROTOCOL = "/p2p-sync/unit-changed/1.0.0";

    private final SyncAppCtrl controller;

    public UnitChangedProtocol(SyncAppCtrl controller) {
        super(PROTOCOL, UnitChangedProto.parser());
        this.controller = controller;
    }

    /**
     * Notifies the device at the other end of the connection, and waits until it has
     * processed the notification.
     *
     * @param unitId only sent to devices hosting a profile which may access the unit
     * @param clocks see {@link OperationBasedSyncUnit#receivedClocks()}
     */
    void send(Connection connection, FullGuid unitId, Map<ParticipantId, Long> clocks) {
        exchange(connection.muxerSession(), UnitChangedProto.newBuilder()
                .setUnitId(unitId.toProto())
                .addAllClocks(AuthorClocksHelper.toProto(clocks)).build(), UnitChangedResponseProto.parser());
    }

    @Override
    protected UnitChangedResponseProto handle(P2PStream stream, UnitChangedProto notification) {
        var peer = stream.getRemotePeer()
                .orElseThrow(() -> new IllegalStateException("The connection is not secured"));
        controller.unitChanged(peer.id(), notification);
        return UnitChangedResponseProto.getDefaultInstance();
    }
}
