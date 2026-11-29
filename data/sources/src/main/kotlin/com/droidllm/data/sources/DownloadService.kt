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
 * 3. mirrors progress into the notification and offers a **cancel** action that stops a transfer
 *    while leaving it resumable.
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
    /** The coroutine running each request, so a cancel action can target the right transfer. */
    private val jobs = ConcurrentHashMap<DownloadRequest, Job>()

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
        if (intent?.action == ACTION_CANCEL) {
            cancelTransfer(intent)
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
        // cancel tap can never arrive before the transfer is tracked, and never untrack a live one.
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                run(request)
            } finally {
                jobs.remove(request)
            }
        }
        jobs[request] = job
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
     * Handles the notification's cancel tap: stops [request][DownloadRequest]'s transfer, which
     * [FileDownloader] leaves as a resumable `PAUSED` job rather than a failure.
     */
    private fun cancelTransfer(intent: Intent) {
        val request = intent.getSerializableExtra(EXTRA_REQUEST, DownloadRequest::class.java)
        val job = request?.let { jobs[it] }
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
                val completed = engine.download(request) { bytes, total ->
                    publish(notification(request, bytes, total, finished = false))
                }
                publish(notification(request, completed.bytesDownloaded, completed.bytesDownloaded, finished = true))
            }
        } catch (canceled: CancellationException) {
            // Leave a resting "Cancelled" notification: the job row is already PAUSED (resumable),
            // and the in-flight notification's cancel action must not outlive its own tap.
            publish(notification(request, 0L, request.expectedSizeBytes, finished = true, canceled = true))
            throw canceled
        } catch (failure: Exception) {
            publish(notification(request, 0L, request.expectedSizeBytes, finished = true, failure = failure.message))
        } finally {
            finish()
        }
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
    ): Notification {
        val builder = Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_download)
            .setContentTitle(request.target.name)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setOngoing(!finished)

        when {
            failure != null -> builder.setContentText("Download failed: $failure")
            canceled -> builder.setContentText("Download cancelled")
            finished -> builder.setContentText("Downloaded ${formatBytes(progress)}")
            total != null && total > 0L -> builder
                .setContentText("${formatBytes(progress)} of ${formatBytes(total)}")
                .setProgress(PROGRESS_SCALE, ((progress * PROGRESS_SCALE) / total).toInt().coerceIn(0, PROGRESS_SCALE), false)
            else -> builder
                .setContentText("Starting…")
                .setProgress(PROGRESS_SCALE, 0, true)
        }
        if (finished) builder.setProgress(0, 0, false)
        // Only an in-flight transfer has something left to cancel.
        if (!finished) {
            builder.addAction(
                Notification.Action.Builder(
                    Icon.createWithResource(this, R.drawable.ic_download),
                    "Cancel",
                    cancelIntent(request),
                ).build(),
            )
        }
        return builder.build()
    }

    /** A service intent that stops [request]'s transfer; a unique request code keeps them apart. */
    private fun cancelIntent(request: DownloadRequest): PendingIntent =
        PendingIntent.getService(
            this,
            request.hashCode(),
            cancelIntentFor(this, request),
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
        private const val KIB = 1024.0
        private val UNITS = arrayOf("KiB", "MiB", "GiB", "TiB")

        internal const val ACTION_DOWNLOAD = "com.droidllm.data.sources.action.DOWNLOAD"
        internal const val ACTION_CANCEL = "com.droidllm.data.sources.action.CANCEL"
        internal const val EXTRA_REQUEST = "com.droidllm.data.sources.extra.DOWNLOAD_REQUEST"

        /**
         * Runs [request]'s transfer in the foreground. Safe to call from anywhere; concurrent calls
         * queue up and drain one after another.
         */
        fun start(context: Context, request: DownloadRequest) {
            context.startForegroundService(intentFor(context, request))
        }

        /** The intent [start] sends — exposed so tests can drive the service directly. */
        internal fun intentFor(context: Context, request: DownloadRequest): Intent =
            Intent(context, DownloadService::class.java)
                .setAction(ACTION_DOWNLOAD)
                .putExtra(EXTRA_REQUEST, request)

        /** A request to stop [request]'s transfer; the job row is left `PAUSED`, so it can resume. */
        internal fun cancelIntentFor(context: Context, request: DownloadRequest): Intent =
            Intent(context, DownloadService::class.java)
                .setAction(ACTION_CANCEL)
                .putExtra(EXTRA_REQUEST, request)
    }
}
