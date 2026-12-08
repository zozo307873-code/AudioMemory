package com.audiomemory.app

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import java.io.File
import java.io.RandomAccessFile
import java.util.concurrent.Executors

/**
 * خدمة أمامية (Foreground Service) من نوع microphone.
 * خيط واحد يقرأ AudioRecord باستمرار ويكتب إلى ملف WAV؛ عند اكتمال دقيقة
 * يُغلق الملف ويُفتح التالي داخل نفس الحلقة (بدون إيقاف AudioRecord) فلا تضيع عينات.
 * الحذف التلقائي يعمل في خيط منفصل حتى لا يؤخر التسجيل.
 */
class RecorderService : Service() {

    companion object {
        const val ACTION_START = "com.audiomemory.app.START"
        const val ACTION_PAUSE = "com.audiomemory.app.PAUSE"
        const val ACTION_RESUME = "com.audiomemory.app.RESUME"
        const val ACTION_STOP = "com.audiomemory.app.STOP"
        private const val CHANNEL = "recording"
        private const val NOTIF_ID = 1
        const val SEGMENT_SECONDS = 60

        fun start(ctx: Context) {
            ContextCompat.startForegroundService(
                ctx, Intent(ctx, RecorderService::class.java).setAction(ACTION_START)
            )
        }

        fun send(ctx: Context, action: String) {
            ctx.startService(Intent(ctx, RecorderService::class.java).setAction(action))
        }
    }

    private lateinit var storage: Storage
    private lateinit var settings: Settings
    private val cleanup = Executors.newSingleThreadExecutor()

    @Volatile private var worker: Thread? = null
    @Volatile private var stopRequested = false
    @Volatile private var pauseRequested = false
    @Volatile private var currentFile: File? = null
    private var wakeLock: PowerManager.WakeLock? = null

    // تُستخدم من خيط التسجيل فقط
    private var out: RandomAccessFile? = null
    private var segBytes = 0L
    private var rate = 16000

    override fun onCreate() {
        super.onCreate()
        storage = Storage(this)
        settings = Settings(this)
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, "التسجيل", NotificationManager.IMPORTANCE_LOW)
        )
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> startRecording()
            ACTION_PAUSE -> { pauseRequested = true }
            ACTION_RESUME -> { pauseRequested = false }
            ACTION_STOP -> { stopRequested = true; pauseRequested = false }
        }
        if (worker == null && intent?.action != ACTION_START) stopSelf()
        // لا نطلب إعادة التشغيل تلقائياً: إن قتل النظام الخدمة يتوقف التسجيل ولا يُدَّعى غير ذلك.
        return START_NOT_STICKY
    }

    private fun startRecording() {
        if (worker != null) return
        try {
            ServiceCompat.startForeground(
                this, NOTIF_ID, buildNotification(false), ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            )
        } catch (e: Exception) {
            RecorderState.error = "تعذّر بدء الخدمة: ${e.message}"
            stopSelf()
            return
        }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            fail("إذن الميكروفون غير ممنوح")
            return
        }
        stopRequested = false
        pauseRequested = false
        RecorderState.error = null
        RecorderState.sessionMs = 0L
        val pm = getSystemService(POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "AudioMemory:rec").apply {
            setReferenceCounted(false)
            acquire()
        }
        val t = Thread({ recordLoop() }, "AM-Recorder")
        worker = t
        t.start()
    }

    private fun recordLoop() {
        rate = settings.quality.sampleRate
        storage.repairHeaders(null)

        val minBuf = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val rec: AudioRecord = try {
            AudioRecord(
                MediaRecorder.AudioSource.MIC, rate,
                AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
                maxOf(minBuf, rate * 2 * 2)      // ≈ ثانيتان من الصوت كحاجز أمان ضد بطء الكتابة
            )
        } catch (e: Exception) {
            fail("تعذّر تهيئة الميكروفون: ${e.message}")
            return
        }
        if (rec.state != AudioRecord.STATE_INITIALIZED) {
            rec.release()
            fail("تعذّر تهيئة الميكروفون")
            return
        }

        val buf = ByteArray(rate / 10 * 2)       // 100 ميلي ثانية
        val segMax = rate * 2L * SEGMENT_SECONDS
        var total = 0L
        try {
            rec.startRecording()
            if (rec.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                throw IllegalStateException("الميكروفون مستخدم من تطبيق آخر")
            }
            RecorderState.status = RecStatus.RECORDING
            notifyState(false)

            while (!stopRequested) {
                if (pauseRequested) {
                    closeSegment()
                    try { rec.stop() } catch (e: Exception) { }
                    RecorderState.status = RecStatus.PAUSED
                    notifyState(true)
                    while (pauseRequested && !stopRequested) Thread.sleep(100)
                    if (stopRequested) break
                    rec.startRecording()
                    RecorderState.status = RecStatus.RECORDING
                    notifyState(false)
                    continue
                }

                val n = rec.read(buf, 0, buf.size)
                if (n < 0) throw IllegalStateException("خطأ في قراءة الصوت ($n)")
                var off = 0
                while (off < n) {
                    val o = out ?: openSegment(n - off)
                    val take = minOf((n - off).toLong(), segMax - segBytes).toInt()
                    o.write(buf, off, take)
                    segBytes += take
                    off += take
                    total += take
                    if (segBytes >= segMax) closeSegment()   // الحدّ يقع داخل نفس الحلقة: لا فجوة
                }
                RecorderState.sessionMs = total * 1000L / (rate * 2L)
            }
        } catch (e: Exception) {
            RecorderState.error = "توقف التسجيل: ${e.message}"
        } finally {
            closeSegment()
            try { rec.stop() } catch (e: Exception) { }
            rec.release()
            finishService()
        }
    }

    private fun openSegment(pendingBytes: Int): RandomAccessFile {
        val start = System.currentTimeMillis() - pendingBytes * 1000L / (rate * 2)
        val f = storage.newSegmentFile(start, rate)
        val raf = RandomAccessFile(f, "rw")
        raf.setLength(0)
        raf.write(Wav.header(0, rate))
        out = raf
        currentFile = f
        segBytes = 0L
        return raf
    }

    private fun closeSegment() {
        val o = out ?: return
        try {
            o.seek(0)
            o.write(Wav.header(segBytes, rate))
            o.close()
        } catch (e: Exception) {
        }
        out = null
        segBytes = 0L
        val keepMs = settings.retentionMinutes * 60_000L
        try {
            cleanup.execute { storage.enforceRetention(keepMs, currentFile) }
        } catch (e: Exception) {
        }
    }

    private fun fail(msg: String) {
        RecorderState.error = msg
        finishService()
    }

    private fun finishService() {
        Handler(Looper.getMainLooper()).post {
            RecorderState.status = RecStatus.IDLE
            wakeLock?.let { if (it.isHeld) it.release() }
            wakeLock = null
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            worker = null
            stopSelf()
        }
    }

    private fun notifyState(paused: Boolean) {
        getSystemService(NotificationManager::class.java).notify(NOTIF_ID, buildNotification(paused))
    }

    private fun buildNotification(paused: Boolean): Notification {
        val open = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE
        )
        fun act(a: String, code: Int) = PendingIntent.getService(
            this, code, Intent(this, RecorderService::class.java).setAction(a),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle(if (paused) "الذاكرة الصوتية — متوقفة مؤقتاً" else "الذاكرة الصوتية — الميكروفون قيد التسجيل")
            .setContentText("يُحتفظ بآخر ${settings.retentionMinutes} دقيقة على هذا الهاتف فقط")
            .setContentIntent(open)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .addAction(0, if (paused) "استئناف" else "إيقاف مؤقت", act(if (paused) ACTION_RESUME else ACTION_PAUSE, 1))
            .addAction(0, "إيقاف", act(ACTION_STOP, 2))
            .build()
    }

    override fun onDestroy() {
        // إن دُمّرت الخدمة (مثلاً من النظام) نطلب من الخيط إنهاء الملف الحالي بشكل سليم
        stopRequested = true
        pauseRequested = false
        super.onDestroy()
    }
}
