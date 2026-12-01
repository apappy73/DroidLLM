package com.droidllm.data.sources

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.os.IBinder
import android.os.SystemClock
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Foreground host for [FileDownloader] (`docs/03-sources-and-store.md` §5,
 * `docs/00-architecture.md` §4/D6).
 *
 * A transfer has to outlive the screen that started it, so it runs inside a `dataSync` foreground
 * service with a progress notification rather than in a caller-owned coroutine. The service is a
 * thin shell: [FileDownloader] still owns the transfer, the resume logic, the verification and the
 * `download_jobs` row, while this class only
 *
 * 1. promotes itself to the foreground so the process is not killed mid-transfer,
 * 2. runs queued transfers **one at a time** — network and storage are shared, and a phone gains
 *    nothing from concurrent transfers until parallel ranges exist, and
 * 3. mirrors progress — bytes, rate and time left — into the notification and offers a **pause**
 *    action that stops a transfer while leaving it resumable.
 *
 * Losing the service is safe: the `.part` file and the job row survive, so a later [start] carrying
 * the same [DownloadRequest.jobId] resumes where it stopped (`START_NOT_STICKY` — no silent restart).
 *
 * The host application owns dependency wiring (`:app`, `docs/00-architecture.md` §2), so it assigns
 * [downloader] once during startup; nothing here constructs an HTTP client or a database.
 */
class DownloadService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    /** Serializes transfers so a burst of [start] calls drains one after another. */
    private val transfers = Mutex()
    /** How many requests are queued or running; the service stops when it reaches zero. */
    private val inFlight = AtomicInteger(0)
    /** The coroutine running each request, keyed by model, so a pause action can target it. */
    private val jobs = ConcurrentHashMap<Long, Job>()
    /**
     * The last progress sample, so a rate can be derived from the delta between two callbacks. One
     * tracker is enough because [transfers] keeps only one transfer running at a time.
     */
    private var sampleBytes = 0L
    private var sampleAt = 0L

    override fun onCreate() {
        super.onCreate()
        notificationManager().createNotificationChannel(
            NotificationChannel(CHANNEL_ID, CHANNEL_NAME, NotificationManager.IMPORTANCE_LOW).apply {
                description = CHANNEL_DESCRIPTION
                setShowBadge(false)
            },
        )
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_PAUSE) {
            pauseTransfer(intent)
            return START_NOT_STICKY
        }
        val request = intent?.getSerializableExtra(EXTRA_REQUEST, DownloadRequest::class.java)
        if (request == null) {
            stopSelf(startId)
            return START_NOT_STICKY
        }
        inFlight.incrementAndGet()
        // Deliberately synchronous: the platform demands startForeground within seconds of
        // startForegroundService, and this call is what buys the long-running allowance.
        startForeground(
            NOTIFICATION_ID,
            notification(request, progress = 0L, total = request.expectedSizeBytes, finished = false),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
        )
        // Register before starting: a LAZY coroutine neither runs nor finishes until `start`, so a
        // pause tap can never arrive before the transfer is tracked, and never untrack a live one.
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                run(request)
            } finally {
                jobs.remove(request.modelId)
            }
        }
        jobs[request.modelId] = job
        job.start()
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        // Cancels in-flight transfers; FileDownloader turns that into a resumable PAUSED job row.
        scope.cancel()
        super.onDestroy()
    }

    /**
     * Handles the notification's pause tap: stops this model's transfer, which [FileDownloader]
     * leaves as a resumable `PAUSED` job rather than a failure
     * (`docs/08-improvement-plan.md` §3.3 B9).
     */
    private fun pauseTransfer(intent: Intent) {
        val modelId = intent.getLongExtra(EXTRA_MODEL_ID, NO_MODEL_ID)
        val job = jobs[modelId]
        if (job == null) {
            // The transfer already settled. Do not linger if this intent happened to start the
            // service on its own (a stale notification tap after the service stopped).
            if (inFlight.get() == 0) stopSelf()
            return
        }
        job.cancel()
    }

    private suspend fun run(request: DownloadRequest) {
        try {
            transfers.withLock {
                val engine = checkNotNull(downloader) {
                    "DownloadService.downloader was not assigned; the host application must set it at startup."
                }
                sampleBytes = 0L
                sampleAt = SystemClock.elapsedRealtime()
                val completed = engine.download(request) { bytes, total ->
                    publish(notification(request, bytes, total, finished = false, rate = sampleRate(bytes)))
                }
                publish(notification(request, completed.bytesDownloaded, completed.bytesDownloaded, finished = true))
            }
        } catch (canceled: CancellationException) {
            // Leave a resting "Paused" notification: the job row is already PAUSED (resumable),
            // and the in-flight notification's pause action must not outlive its own tap.
            publish(notification(request, 0L, request.expectedSizeBytes, finished = true, canceled = true))
            throw canceled
        } catch (failure: Exception) {
            publish(notification(request, 0L, request.expectedSizeBytes, finished = true, failure = failure.message))
        } finally {
            finish()
        }
    }

    /**
     * The transfer rate since the previous sample, in bytes/second, or `null` while there is not yet
     * a delta to divide by. Updates the sample as a side effect, so the next call measures from here.
     */
    private fun sampleRate(bytes: Long): Long? {
        val now = SystemClock.elapsedRealtime()
        val elapsed = now - sampleAt
        val rate = if (elapsed > 0L && bytes >= sampleBytes) (bytes - sampleBytes) * 1_000L / elapsed else null
        sampleBytes = bytes
        sampleAt = now
        return rate
    }

    /** Stops the service once the last queued transfer is done. */
    private fun finish() {
        if (inFlight.decrementAndGet() != 0) return
        // Detach so the final state lingers after the service stops; the job row, not the
        // notification, stays the source of truth for the UI.
        stopForeground(STOP_FOREGROUND_DETACH)
        stopSelf()
    }

    private fun notification(
        request: DownloadRequest,
        progress: Long,
        total: Long?,
        finished: Boolean,
        failure: String? = null,
        canceled: Boolean = false,
        rate: Long? = null,
    ): Notification {
        val builder = Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_download)
            .setContentTitle(request.target.name)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setOngoing(!finished)

        when {
            failure != null -> builder.setContentText("Download failed: $failure")
            canceled -> builder.setContentText("Download paused")
            finished -> builder.setContentText("Downloaded ${formatBytes(progress)}")
            total != null && total > 0L -> builder
                .setContentText(progressText(progress, total, rate))
                .setProgress(PROGRESS_SCALE, ((progress * PROGRESS_SCALE) / total).toInt().coerceIn(0, PROGRESS_SCALE), false)
            else -> builder
                .setContentText("Starting…")
                .setProgress(PROGRESS_SCALE, 0, true)
        }
        if (finished) builder.setProgress(0, 0, false)
        // Only an in-flight transfer has something left to pause.
        if (!finished) {
            builder.addAction(
                Notification.Action.Builder(
                    Icon.createWithResource(this, R.drawable.ic_download),
                    "Pause",
                    pauseIntent(request),
                ).build(),
            )
        }
        return builder.build()
    }

    /** `2.4 GiB of 4.0 GiB · 8.5 MiB/s · 3m 12s left`, dropping the parts that are not known yet. */
    private fun progressText(progress: Long, total: Long, rate: Long?): String {
        val base = "${formatBytes(progress)} of ${formatBytes(total)}"
        if (rate == null || rate <= 0L) return base
        val left = (total - progress).coerceAtLeast(0L)
        return "$base · ${formatBytes(rate)}/s · ${formatEta(left / rate)} left"
    }

    /** A coarse "time left": seconds under a minute, then minutes, then hours. */
    private fun formatEta(seconds: Long): String = when {
        seconds < 60L -> "${seconds}s"
        seconds < 3_600L -> "${seconds / 60L}m ${seconds % 60L}s"
        else -> "${seconds / 3_600L}h ${(seconds % 3_600L) / 60L}m"
    }

    /** A service intent that pauses [request]'s transfer. */
    private fun pauseIntent(request: DownloadRequest): PendingIntent =
        PendingIntent.getService(
            this,
            request.modelId.toInt(),
            pauseIntentFor(this, request.modelId),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

    private fun publish(notification: Notification) {
        notificationManager().notify(NOTIFICATION_ID, notification)
    }

    private fun notificationManager(): NotificationManager = getSystemService(NotificationManager::class.java)

    private fun formatBytes(bytes: Long): String {
        if (bytes < KIB) return "$bytes B"
        var value = bytes.toDouble() / KIB
        var unit = 0
        while (value >= KIB && unit < UNITS.lastIndex) {
            value /= KIB
            unit++
        }
        return String.format(Locale.US, "%.1f %s", value, UNITS[unit])
    }

    companion object {
        /**
         * The engine the service runs. The host application (which owns DI) assigns it once during
         * startup, before the first [start]; tests assign it directly.
         */
        @Volatile
        var downloader: FileDownloader? = null

        private const val CHANNEL_ID = "model-downloads"
        private const val CHANNEL_NAME = "Model downloads"
        private const val CHANNEL_DESCRIPTION = "Progress of model downloads running in the background."
        private const val NOTIFICATION_ID = 1
        private const val PROGRESS_SCALE = 100
        private const val NO_MODEL_ID = -1L
        private const val KIB = 1024.0
        private val UNITS = arrayOf("KiB", "MiB", "GiB", "TiB")

        internal const val ACTION_DOWNLOAD = "com.droidllm.data.sources.action.DOWNLOAD"
        internal const val ACTION_PAUSE = "com.droidllm.data.sources.action.PAUSE"
        internal const val EXTRA_REQUEST = "com.droidllm.data.sources.extra.DOWNLOAD_REQUEST"
        internal const val EXTRA_MODEL_ID = "com.droidllm.data.sources.extra.MODEL_ID"

        /**
         * Runs [request]'s transfer in the foreground. Safe to call from anywhere; concurrent calls
         * queue up and drain one after another.
         */
        fun start(context: Context, request: DownloadRequest) {
            context.startForegroundService(intentFor(context, request))
        }

        /**
         * Stops [modelId]'s transfer, leaving its job row `PAUSED` so [start] can resume it
         * (`docs/08-improvement-plan.md` §3.3 B9). A no-op when nothing is running for that model —
         * the service is only woken to deliver the pause, never promoted to the foreground for it.
         */
        fun pause(context: Context, modelId: Long) {
            context.startService(pauseIntentFor(context, modelId))
        }

        /** The intent [start] sends — exposed so tests can drive the service directly. */
        internal fun intentFor(context: Context, request: DownloadRequest): Intent =
            Intent(context, DownloadService::class.java)
                .setAction(ACTION_DOWNLOAD)
                .putExtra(EXTRA_REQUEST, request)

        /** A request to pause [modelId]'s transfer; the job row is left `PAUSED`, so it can resume. */
        internal fun pauseIntentFor(context: Context, modelId: Long): Intent =
            Intent(context, DownloadService::class.java)
                .setAction(ACTION_PAUSE)
                .putExtra(EXTRA_MODEL_ID, modelId)
    }
}
