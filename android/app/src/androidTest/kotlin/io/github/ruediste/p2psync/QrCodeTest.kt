package io.github.ruediste.p2psync

import androidx.compose.foundation.layout.width
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.github.ruediste.p2psync.profile.AccessKeyQrCode
import com.github.ruediste.p2psync.util.QrCodes
import com.github.ruediste.p2psync.profile.DeviceProfileConfigs
import io.github.ruediste.p2psync.ui.P2pSyncTheme
import io.github.ruediste.p2psync.ui.QrCode
import org.junit.Assert.assertArrayEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class QrCodeTest {
    @get:Rule
    val compose = createComposeRule()

    /** Verifies that scanning what is painted on the screen results in the exported profile. */
    @Test
    fun paintedCodeIsScanned() {
        val exported = DeviceProfileConfigs.serialize(DeviceProfileConfigs.generate("Zoë"))
        compose.setContent { P2pSyncTheme { QrCode(AccessKeyQrCode.create(exported), "", Modifier.width(280.dp)) } }
        val image = compose.onNodeWithTag("qrCode").captureToImage().asAndroidBitmap()
        val pixels = IntArray(image.width * image.height)
        image.getPixels(pixels, 0, image.width, 0, 0, image.width, image.height)
        val luminance = ByteArray(pixels.size) { (pixels[it] and 0xff).toByte() }
        val content = QrCodes.scan(luminance, image.width, image.width, image.height).orElseThrow()
        assertArrayEquals(exported, AccessKeyQrCode.parse(content).orElseThrow())
    }
}
