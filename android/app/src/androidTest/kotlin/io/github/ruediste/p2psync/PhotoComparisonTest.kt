package io.github.ruediste.p2psync

import android.graphics.Bitmap
import android.graphics.Color
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.github.ruediste.p2psync.photo.PhotoQuality
import com.github.ruediste.p2psync.photo.PhotoService.PhotoFile
import io.github.ruediste.p2psync.platform.AndroidPhotoSource
import io.github.ruediste.p2psync.ui.LocalUi
import io.github.ruediste.p2psync.ui.P2pSyncTheme
import io.github.ruediste.p2psync.ui.PhotoComparisonScreen
import io.github.ruediste.p2psync.ui.Ui
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import kotlin.random.Random

@OptIn(ExperimentalTestApi::class)
@RunWith(AndroidJUnit4::class)
class PhotoComparisonTest {
    @get:Rule
    val compose = createComposeRule()
    private val app = P2pSyncApp.of(InstrumentationRegistry.getInstrumentation().targetContext)

    /** A photo with a gradient and some noise in a high quality. */
    private class TestPhoto : PhotoFile {
        private val data = ByteArrayOutputStream().also { out ->
            val random = Random(1)
            val pixels = IntArray(1200 * 900) {
                val noise = random.nextInt(5)
                Color.rgb(60 + it % 1200 / 10 + noise, 90 + it / 1200 / 8 + noise, 180 + noise)
            }
            Bitmap.createBitmap(pixels, 1200, 900, Bitmap.Config.ARGB_8888).compress(Bitmap.CompressFormat.JPEG, 100, out)
        }.toByteArray()

        override fun name() = "photo.jpg"
        override fun size() = data.size.toLong()
        override fun modifiedAt() = 0L
        override fun open() = ByteArrayInputStream(data)
    }

    private fun waitForTag(tag: String) = compose.waitUntilAtLeastOneExists(hasTestTag(tag), 60_000)

    /**
     * Compares a photo, swaps the versions, enters an own target, answers a blind test and uses the own target.
     * Verifies which version is shown, that the own target is returned, that no photo is added to any library, and that
     * the files are deleted.
     */
    @Test
    fun qualityIsChosenByComparing() {
        val phone = app.awaitDeviceBlocking()!!
        fun photos() = phone.device.localProfiles().sumOf { phone.device.photos.timeline(it.id()).size }
        val before = photos()
        var chosen: PhotoQuality? = null
        compose.setContent {
            P2pSyncTheme {
                CompositionLocalProvider(LocalUi provides Ui(app, phone, SnackbarHostState())) {
                    if (chosen == null)
                        PhotoComparisonScreen(AndroidPhotoSource(app), PhotoQuality.BEST, {}, listOf(TestPhoto())) { chosen = it }
                }
            }
        }
        waitForTag("spaceSaved")
        waitForTag("comparedVersion")
        compose.onNodeWithTag("comparedVersion").assertTextEquals("Original")
        compose.onNodeWithTag("comparison").performClick()
        compose.waitUntil(10_000) {
            runCatching { compose.onNodeWithTag("comparedVersion").assertTextEquals("Reduced to 85") }.isSuccess
        }
        compose.onNodeWithTag("zoomMenu").performClick()
        compose.onNodeWithTag("zoom4").performClick()
        compose.onNodeWithTag("compareMenu").performClick()
        compose.onNodeWithTag("compareOwn").performClick()
        compose.onNodeWithTag("ownTarget").performTextInput("80")
        compose.onNodeWithTag("ownTargetConfirm").performClick()
        waitForTag("spaceSaved")
        compose.onNodeWithTag("blindTest").performScrollTo().performClick()
        waitForTag("blindTestQuestion")
        while (runCatching { compose.onNodeWithTag("answerCannotTell").performScrollTo().performClick() }.isSuccess)
            compose.waitForIdle()
        waitForTag("blindTestResult")
        compose.onNodeWithTag("useQuality").performScrollTo().performClick()
        compose.waitForIdle()
        assertEquals(PhotoQuality(80), chosen)
        assertEquals(before, photos())
        compose.waitUntil(10_000) { File(app.cacheDir, "photo-comparison").listFiles().orEmpty().isEmpty() }
        assertTrue(chosen!!.isOwnTarget)
    }
}
