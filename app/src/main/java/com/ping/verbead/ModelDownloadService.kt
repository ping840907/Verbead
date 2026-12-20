package com.ping.verbead

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import com.ping.verbead.engine.AsrCatalog
import com.ping.verbead.engine.ModelConfig
import com.ping.verbead.engine.ModelDownloadSpec
import com.ping.verbead.engine.ModelDownloadState
import com.ping.verbead.util.label
import com.ping.verbead.engine.ModelDownloader
import com.ping.verbead.engine.TtsCatalog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Runs model downloads as a foreground service so they keep going when the
 * screen turns off or the user switches to another app — a plain
 * Activity-scoped coroutine would be paused/killed by the system in those
 * cases, but a foreground service (with its notification) is protected.
 */
class ModelDownloadService : Service() {

    override fun attachBaseContext(newBase: android.content.Context) {
        super.attachBaseContext(com.ping.verbead.util.AppLocale.wrap(newBase))
    }


    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var job: Job? = null
    private lateinit var downloader: ModelDownloader
    private lateinit var notificationManager: NotificationManager
    private var wakeLock: PowerManager.WakeLock? = null

    override fun onCreate() {
        super.onCreate()
        downloader = ModelDownloader(this)
        notificationManager = getSystemService(NotificationManager::class.java)
        createChannel()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_CANCEL -> {
                stopDownload()
                return START_NOT_STICKY
            }
            ACTION_START -> {
                val engine = intent.getStringExtra(EXTRA_ENGINE) ?: return START_NOT_STICKY
                if (job != null && !job!!.isCompleted) return START_NOT_STICKY
                startDownload(engine)
                return START_NOT_STICKY
            }
            else -> return START_NOT_STICKY
        }
    }

    private fun startDownload(engine: String) {
        val target = ModelDownloadSpec.forEngine(engine)
        val engineLabel = when {
            engine == ModelConfig.OCR_MODEL_TINY -> "PP-OCRv6 Tiny"
            engine == ModelConfig.OCR_MODEL_SMALL -> "PP-OCRv6 Small"
            engine == ModelConfig.OCR_MODEL_KOREAN -> "PP-OCRv5 Korean"
            else -> TtsCatalog.byId(engine)?.name ?: AsrCatalog.byId(engine)?.name ?: "Qwen3-ASR"
        }
        startForeground(NOTIF_ID, buildNotification(getString(R.string.notif_download_preparing, engineLabel), -1))
        acquireWakeLock()

        job = scope.launch {
            val currentJob = coroutineContext[Job]
            val result = downloader.download(target) { progress ->
                if (!isActive || job !== currentJob) return@download
                ModelDownloadState.update(engine, progress)
                notificationManager.notify(NOTIF_ID, buildNotification("$engineLabel：${progress.label(this@ModelDownloadService)}", progress.percent))
            }
            if (!isActive || job !== currentJob) return@launch
            // a freshly downloaded speech model goes into its slot when that slot is empty
            if (result.isSuccess) AsrCatalog.byId(engine)?.let { ModelConfig.useIfSlotEmpty(this@ModelDownloadService, it) }
            if (result.isSuccess) TtsCatalog.byId(engine)?.let { ModelConfig.useTtsModelIfNoneChosen(this@ModelDownloadService, it) }
            ModelDownloadState.clear()
            ModelDownloadState.results.tryEmit(engine to result)
            releaseWakeLock()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
        // A progress callback that is still in flight when the job is cancelled can set the "active" state again after
        // stopDownload() cleared it, which left the settings page stuck on "downloading". Clear it once the job is
        // really finished (unless a newer download has already taken over).
        val started = job
        started?.invokeOnCompletion { if (job === started) ModelDownloadState.clear() }
    }

    private fun stopDownload() {
        job?.cancel()
        ModelDownloadState.clear()
        releaseWakeLock()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        job?.cancel()
        releaseWakeLock()
        super.onDestroy()
    }

    /**
     * Decompression is CPU-bound and can take a long time. A foreground service alone keeps
     * the *process* alive but doesn't stop the OS from clock-throttling the CPU once the
     * screen turns off (that's a separate power-saving mechanism) — a partial wake lock keeps
     * the CPU running at normal speed without turning the screen on. Capped at 45 minutes as a
     * safety net against a leak; released as soon as the download finishes either way.
     */
    private fun acquireWakeLock() {
        val pm = getSystemService(PowerManager::class.java)
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "$packageName:model_download").apply {
            setReferenceCounted(false)
            acquire(45 * 60 * 1000L)
        }
    }

    private fun releaseWakeLock() {
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
    }

    private fun buildNotification(text: String, percent: Int) =
        NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(R.string.notif_download_title))
            .setContentText(text)
            .setSmallIcon(R.drawable.ic_mic)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setProgress(100, percent.coerceIn(0, 100), percent < 0)
            .setContentIntent(
                PendingIntent.getActivity(
                    this, 0,
                    Intent(this, ImeSettingsActivity::class.java),
                    PendingIntent.FLAG_IMMUTABLE,
                )
            )
            .build()

    private fun createChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val channel = NotificationChannel(CHANNEL_ID, getString(R.string.notif_download_channel_name), NotificationManager.IMPORTANCE_LOW)
        notificationManager.createNotificationChannel(channel)
    }

    companion object {
        private const val CHANNEL_ID = "model_download"
        private const val NOTIF_ID = 1001
        private const val EXTRA_ENGINE = "engine"
        private const val ACTION_START = "com.ping.verbead.action.START_DOWNLOAD"
        private const val ACTION_CANCEL = "com.ping.verbead.action.CANCEL_DOWNLOAD"

        fun start(context: Context, engine: String) {
            val intent = Intent(context, ModelDownloadService::class.java)
                .setAction(ACTION_START)
                .putExtra(EXTRA_ENGINE, engine)
            context.startForegroundService(intent)
        }

        fun cancel(context: Context) {
            context.startService(Intent(context, ModelDownloadService::class.java).setAction(ACTION_CANCEL))
        }
    }
}
