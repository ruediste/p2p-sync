package io.github.ruediste.p2psync

import android.os.ParcelFileDescriptor
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.github.ruediste.p2psync.libp2p.crypto.KeyType
import com.github.ruediste.p2psync.libp2p.crypto.PrivKey
import com.github.ruediste.p2psync.libp2p.crypto.keys.Ed25519PrivateKey
import com.github.ruediste.p2psync.device.NetworkConfig
import com.github.ruediste.p2psync.device.Device
import com.github.ruediste.p2psync.proto.Contact.ContactProto
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.HexFormat

/**
 * Tests what differs between Android and the desktop: cryptography, the storage and the network.
 * Uses devices of its own, not the one of the app.
 */
@RunWith(AndroidJUnit4::class)
class PlatformTest {
    private val directory = File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir, "devices")
        .apply { deleteRecursively(); mkdirs() }
    private val devices = ArrayList<Device>()

    @After
    fun tearDown() {
        devices.forEach { it.close() }
        directory.deleteRecursively()
    }

    private fun start(name: String) = Device().also { devices.add(it); it.start(File(directory, "$name.db").path, name) }

    private fun waitFor(what: String, seconds: Int = 30, condition: () -> Boolean) {
        val end = System.nanoTime() + seconds * 1_000_000_000L
        while (!condition()) {
            assertTrue("Timeout: $what", System.nanoTime() < end)
            Thread.sleep(50)
        }
    }

    /**
     * Signs using the key of the first and second test vector of RFC 8032, section 7.1. Verifies
     * the public key and the signature, and that a changed message is refused.
     */
    @Test
    fun ed25519MatchesTestVectors() {
        val hex = HexFormat.of()
        for ((seed, publicKey, message, signature) in listOf(
            listOf("9d61b19deffd5a60ba844af492ec2cc44449c5697b326919703bac031cae7f60",
                "d75a980182b10ab7d54bfed3c964073a0ee172f3daa62325af021a68f707511a", "",
                "e5564300c360ac729086e2cc806e828a84877f1eb8e5d974d873e065224901555fb8821590a33bacc61e39701cf9b46bd25bf5f0595bbe24655141438e7a100b"),
            listOf("4ccd089b28ff96da9db6c346ec114e0f5b8a319f35aba624da8cf6ed4fb8a6fb",
                "3d4017c3e843895a92b70aa74d1b7ebc9c982ccf2ec4968cc0cd55f12af4660c", "72",
                "92a009a9f0d4cab8720e820b5f642540a2b27b5416503f8fb3762223ebdb69da085ac1e43e15996e458f3613d0f11d8c387b2eaeb4302aeeb00d291612bb0c00"))) {
            val key = Ed25519PrivateKey.unmarshal(hex.parseHex(seed))
            val data = hex.parseHex(message)
            assertEquals(publicKey, hex.formatHex(key.publicKey().raw()))
            assertEquals(signature, hex.formatHex(key.sign(data)))
            assertTrue(key.publicKey().verify(data, hex.parseHex(signature)))
            assertFalse(key.publicKey().verify(data + 1, hex.parseHex(signature)))
        }
        val generated = PrivKey.generate(KeyType.ED25519)
        assertTrue(generated.publicKey().verify(byteArrayOf(1), generated.sign(byteArrayOf(1))))
    }

    /** Verifies that the data is still there after closing and opening the storage. */
    @Test
    fun storageIsReopened() {
        val device = start("a")
        val alice = device.createProfile("Alice")
        device.modifying { device.profileSyncUnit(alice).contacts.create(ContactProto.newBuilder().setFirstName("Bob").build()) }
        device.close()
        devices.clear()
        val reopened = start("a")
        assertEquals(listOf("Bob"), reopened.reading { reopened.profileSyncUnit(alice).contacts.list() }.map { it.displayName() })
    }

    /**
     * Two devices of the same profile find each other using mDNS in the Wi-Fi of the phone. Verifies
     * that one joins the profile of the other, and that later changes arrive. This includes the
     * handshake with X25519 and ChaCha20-Poly1305.
     */
    @Test
    fun devicesFindEachOtherAndSynchronize() {
        permitLocalNetwork()
        val app = P2pSyncApp.of(InstrumentationRegistry.getInstrumentation().targetContext)
        val lock = app.getSystemService(android.net.wifi.WifiManager::class.java).createMulticastLock("test")
        lock.acquire()
        try {
            val a = start("a")
            val b = start("b")
            val alice = a.createProfile("Alice")
            a.modifying { a.profileSyncUnit(alice).contacts.create(ContactProto.newBuilder().setFirstName("Bob").build()) }
            b.importAccessKey(a.exportAccessKey(alice))
            a.startNetwork(NetworkConfig.localNetwork())
            b.startNetwork(NetworkConfig.localNetwork())
            waitFor("discovery", 40) { a.network().peers().isNotEmpty() && b.network().peers().isNotEmpty() }
            waitFor("joining") { b.hasProfileSyncUnit(alice) }
            fun names(device: Device) = device.reading { device.profileSyncUnit(alice).contacts.list() }.map { it.displayName() }
            assertEquals(listOf("Bob"), names(b))
            b.modifying { b.profileSyncUnit(alice).contacts.create(ContactProto.newBuilder().setFirstName("Carol").build()) }
            waitFor("change") { names(a).size == 2 }
        } finally {
            lock.release()
        }
    }

    companion object {
        fun shell(command: String): String {
            val output = InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand(command)
            return ParcelFileDescriptor.AutoCloseInputStream(output).use { String(it.readBytes()) }
        }

        fun permitLocalNetwork() {
            val packageName = InstrumentationRegistry.getInstrumentation().targetContext.packageName
            if (android.os.Build.VERSION.SDK_INT >= 37)
                shell("pm grant $packageName android.permission.ACCESS_LOCAL_NETWORK")
            shell("pm grant $packageName android.permission.POST_NOTIFICATIONS")
        }
    }
}
