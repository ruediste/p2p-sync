package io.github.ruediste.p2psync.photo

import android.app.ActivityManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import io.github.ruediste.p2psync.platform.BitmapPhoto
import com.github.ruediste.p2psync.photo.JpegMetadata
import com.github.ruediste.p2psync.photo.PhotoReducer
import com.github.ruediste.p2psync.photo.PhotoReducer.Outcome
import io.github.ruediste.p2psync.R
import kotlinx.coroutines.flow.MutableStateFlow
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.concurrent.thread

/** The choices for a run. */
data class PhotoTestOptions(val codecs: List<String>, val target: Double, val tiles: Int, val threads: Int)

/** @param photo null if the run is completed */
data class PhotoTestProgress(val done: Int, val total: Int, val photo: String?, val csv: File)

/**
 * Processes all photos in the directory "photos" of the app, and writes the results to "results", see
 * spikes/photo-reduction/README.md. Both are in Android/data/io.github.ruediste.p2psync.debug/files.
 */
object PhotoTest {
    private const val TAG = "PhotoTest"
    val progress = MutableStateFlow<PhotoTestProgress?>(null)

    /** Set to stop after the current photo. */
    @Volatile
    var stopped = false

    fun photos(context: Context) = File(context.getExternalFilesDir(null), "photos").apply { mkdirs() }

    fun results(context: Context) = File(context.getExternalFilesDir(null), "results").apply { mkdirs() }

    fun resultOf(context: Context, photo: File, codec: String) = File(
        results(context), "${photo.name}.$codec." + when {
            codec.startsWith("avif") -> "avif"
            codec == "webp" -> "webp"
            else -> "jpg"
        }
    )

    fun run(context: Context, options: PhotoTestOptions) {
        stopped = false
        val photos = photos(context).listFiles().orEmpty().filter { it.isFile }.sortedBy { it.name }
        val csv = File(results(context), "run-" + SimpleDateFormat("yyyyMMdd-HHmmss", Locale.ROOT).format(Date()) + ".csv")
        csv.writeText(
            "photo,format,width,height,original_bytes,outcome,quality,score,bytes,search_steps,verify_steps," +
                "decode_ms,search_ms,verify_ms,max_memory_mb,metadata\n"
        )
        var done = 0
        val total = photos.size * options.codecs.size
        for (photo in photos) for (codec in options.codecs) {
            if (stopped)
                break
            progress.value = PhotoTestProgress(done, total, "${photo.name}, $codec", csv)
            val memory = MemoryWatcher()
            val line = try {
                process(context, photo, codec, options, memory)
            } catch (e: Throwable) {
                // also continues if there was not enough memory
                Log.w(TAG, "Failed: ${photo.name}", e)
                "${photo.name},$codec,,,${photo.length()},FAILED ${e.toString().replace(Regex("[,\n]"), " ")},,,,,,,,,${memory.stop()},"
            }
            Log.i(TAG, line)
            csv.appendText(line + "\n")
            done++
        }
        progress.value = PhotoTestProgress(done, total, null, csv)
    }

    private fun process(context: Context, photo: File, name: String, options: PhotoTestOptions, memory: MemoryWatcher): String {
        val codec = photoCodecs.getValue(name)
        resultOf(context, photo, name).delete()
        val size = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(photo.path, size)
        val prefix = "${photo.name},$name,${size.outWidth},${size.outHeight},${photo.length()}"
        if (!enoughMemory(context, size.outWidth.toLong() * size.outHeight))
            return "$prefix,NOT_ENOUGH_MEMORY,,,,,,,,,${memory.stop()},"
        val file = photo.readBytes()
        val start = System.nanoTime()
        BitmapPhoto.decode(file).use { image ->
            val decodeMillis = (System.nanoTime() - start) / 1_000_000
            val metadata = JpegMetadata.read(file).orElse(null)
            val lost = when {
                image.bitmap.hasGainmap() || image.bitmap.config != Bitmap.Config.ARGB_8888 -> Outcome.HDR.name
                image.bitmap.hasAlpha() -> "TRANSPARENT"
                else -> null
            }
            if (lost != null)
                return "$prefix,$lost,,,,,,$decodeMillis,,,${memory.stop()},"
            val parameters = PhotoReducer.Parameters(
                options.target, options.tiles, PhotoReducer.Parameters.DEFAULT.minimalSaving(), options.threads
            )
            val result = PhotoReducer(parameters).reduce(image, metadata, photo.length(), codec)
            result.data()?.let { resultOf(context, photo, name).writeBytes(it) }
            return "$prefix,${result.outcome()},${result.quality()},${"%.3f".format(Locale.ROOT, result.score())}," +
                "${result.size()},${result.searchSteps()},${result.verifySteps()},$decodeMillis,${result.searchMillis()}," +
                "${result.verifyMillis()},${memory.stop()},${metadata != null && name != "webp"}"
        }
    }

    /** The original and the result are in memory at the same time, and the encoder needs about as much as one of them. */
    private fun enoughMemory(context: Context, pixels: Long): Boolean {
        val info = ActivityManager.MemoryInfo()
        context.getSystemService(ActivityManager::class.java).getMemoryInfo(info)
        return pixels * 4 * 3 < info.availMem - info.threshold
    }
}

/** Measures the largest amount of memory used by the process. */
private class MemoryWatcher {
    @Volatile
    private var running = true
    private var max = 0L
    private val watcher = thread(isDaemon = true, name = "memory-watcher") {
        while (running) {
            max = maxOf(max, current())
            Thread.sleep(50)
        }
    }

    private fun current(): Long = File("/proc/self/status").useLines { lines ->
        lines.first { it.startsWith("VmRSS:") }.filter { it.isDigit() }.toLong() / 1024
    }

    fun stop(): Long {
        running = false
        watcher.join()
        return max
    }
}

/** Keeps the phone running while the photos are processed, also when the screen is off. */
class PhotoTestService : Service() {
    @Volatile
    private var running = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        getSystemService(NotificationManager::class.java)
            .createNotificationChannel(NotificationChannel(CHANNEL, "Photo test", NotificationManager.IMPORTANCE_LOW))
        startForeground(
            NOTIFICATION_ID, Notification.Builder(this, CHANNEL).setSmallIcon(R.drawable.ic_sync)
                .setContentTitle("Reducing photos").setOngoing(true).build(), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        )
        if (running || intent == null)
            return START_NOT_STICKY
        running = true
        val options = PhotoTestOptions(
            intent.getStringArrayExtra(CODECS)!!.toList(), intent.getDoubleExtra(TARGET, 0.0),
            intent.getIntExtra(TILES, 0), intent.getIntExtra(THREADS, 0)
        )
        val lock = getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "p2psync:phototest")
        lock.acquire(MAX_DURATION_MILLIS)
        thread(name = "photo-test") {
            try {
                PhotoTest.run(this, options)
            } finally {
                if (lock.isHeld)
                    lock.release()
                running = false
                stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    /** Android limits the time per day. */
    override fun onTimeout(startId: Int, fgsType: Int) {
        PhotoTest.stopped = true
        stopSelf()
    }

    companion object {
        private const val CHANNEL = "photo-test"
        private const val NOTIFICATION_ID = 100
        private const val MAX_DURATION_MILLIS = 6 * 3600 * 1000L
        private const val CODECS = "codecs"
        private const val TARGET = "target"
        private const val TILES = "tiles"
        private const val THREADS = "threads"

        fun start(context: Context, options: PhotoTestOptions) {
            context.startForegroundService(
                Intent(context, PhotoTestService::class.java).putExtra(CODECS, options.codecs.toTypedArray())
                    .putExtra(TARGET, options.target).putExtra(TILES, options.tiles).putExtra(THREADS, options.threads)
            )
        }
    }
}
