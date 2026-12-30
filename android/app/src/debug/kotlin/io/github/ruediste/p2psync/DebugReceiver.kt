package io.github.ruediste.p2psync

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import com.github.ruediste.p2psync.libp2p.core.PeerId
import com.github.ruediste.p2psync.libp2p.core.PeerInfo
import com.github.ruediste.p2psync.libp2p.core.multiaddr.Multiaddr
import io.github.ruediste.p2psync.background.SyncAlarmReceiver
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * Only part of debug builds, see doc/android.md.
 * - ADD_PEER: makes another device known, as emulators cannot find others using mDNS
 * - OPEN_WINDOW: opens a sync window now, instead of waiting for the next one
 */
class DebugReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val app = P2pSyncApp.of(context)
        if (intent.action!!.endsWith("OPEN_WINDOW")) {
            SyncAlarmReceiver().onReceive(context, intent)
            return
        }
        val peer = PeerInfo(PeerId.fromBase58(intent.getStringExtra("id")), listOf(Multiaddr(intent.getStringExtra("address"))))
        app.scope.launch(Dispatchers.IO) {
            val network = app.awaitDevice()?.device?.network()
            Log.i(P2pSyncApp.TAG, "Adding a peer: ${network != null}")
            network?.peerFound(peer)
        }
    }
}
