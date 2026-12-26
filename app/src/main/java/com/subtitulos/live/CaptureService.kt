package com.subtitulos.live

import android.app.*
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Color
import android.graphics.PixelFormat
import android.media.*
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.view.Gravity
import android.view.WindowManager
import android.widget.TextView
import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.nl.translate.*
import org.json.JSONObject
import org.vosk.Model
import org.vosk.Recognizer
import java.io.File
import java.net.URL
import java.util.zip.ZipInputStream
import kotlin.concurrent.thread

val LANGS = linkedMapOf(
    "Inglés" to Triple("en", "vosk-model-small-en-us-0.15", TranslateLanguage.ENGLISH),
    "Portugués" to Triple("pt", "vosk-model-small-pt-0.3", TranslateLanguage.PORTUGUESE),
    "Francés" to Triple("fr", "vosk-model-small-fr-0.22", TranslateLanguage.FRENCH),
    "Alemán" to Triple("de", "vosk-model-small-de-0.15", TranslateLanguage.GERMAN),
    "Italiano" to Triple("it", "vosk-model-small-it-0.22", TranslateLanguage.ITALIAN),
    "Ruso" to Triple("ru", "vosk-model-small-ru-0.22", TranslateLanguage.RUSSIAN),
    "Japonés" to Triple("ja", "vosk-model-small-ja-0.22", TranslateLanguage.JAPANESE),
    "Coreano" to Triple("ko", "vosk-model-small-ko-0.22", TranslateLanguage.KOREAN),
    "Chino" to Triple("zh", "vosk-model-small-cn-0.22", TranslateLanguage.CHINESE),
)

class CaptureService : Service() {
    private var run = false
    private var rec: AudioRecord? = null
    private var mp: MediaProjection? = null
    private var tv: TextView? = null
    private var last = ""
    private var ready = false
    private val ui = Handler(Looper.getMainLooper())

    override fun onBind(i: Intent?): IBinder? = null

    @Suppress("DEPRECATION")
    override fun onStartCommand(i: Intent?, f: Int, id: Int): Int {
        if (i == null) return START_NOT_STICKY
        getSystemService(NotificationManager::class.java)
            .createNotificationChannel(NotificationChannel("sub", "Subtítulos", NotificationManager.IMPORTANCE_LOW))
        startForeground(
            1,
            Notification.Builder(this, "sub").setContentTitle("Subtítulos en vivo activos")
                .setSmallIcon(android.R.drawable.ic_btn_speak_now).build(),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
        )
        val (lc, modelName, src) = LANGS[i.getStringExtra("lang") ?: ""] ?: LANGS.values.first()
        val proj = getSystemService(MediaProjectionManager::class.java)
            .getMediaProjection(i.getIntExtra("rc", 0), i.getParcelableExtra<Intent>("data")!!)
        proj.registerCallback(object : MediaProjection.Callback() {}, null)
        mp = proj
        overlay()

        val tr = Translation.getClient(
            TranslatorOptions.Builder().setSourceLanguage(src).setTargetLanguage(TranslateLanguage.SPANISH).build()
        )
        say("Preparando traductor…")
        tr.downloadModelIfNeeded(DownloadConditions.Builder().build())
            .addOnSuccessListener { ready = true }
            .addOnFailureListener { say("Error traductor: ${it.message}") }

        run = true
        thread {
            try {
                val recog = Recognizer(loadModel(lc, modelName), 16000f)
                val cfg = AudioPlaybackCaptureConfiguration.Builder(proj)
                    .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                    .addMatchingUsage(AudioAttributes.USAGE_GAME)
                    .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN).build()
                val r = AudioRecord.Builder().setAudioPlaybackCaptureConfig(cfg)
                    .setAudioFormat(
                        AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setSampleRate(16000).setChannelMask(AudioFormat.CHANNEL_IN_MONO).build()
                    ).setBufferSizeInBytes(32000).build()
                rec = r
                r.startRecording()
                say("Escuchando…")
                val buf = ByteArray(4096)
                while (run) {
                    val n = r.read(buf, 0, buf.size)
                    if (n <= 0) continue
                    val fin = recog.acceptWaveForm(buf, n)
                    val t = JSONObject(if (fin) recog.result else recog.partialResult)
                        .optString(if (fin) "text" else "partial")
                    if (t.isNotBlank() && t != last) {
                        last = t
                        ui.post { if (ready) tr.translate(t).addOnSuccessListener { tv?.text = it } }
                    }
                }
            } catch (e: Exception) {
                say("Error: ${e.message}")
            }
        }
        return START_NOT_STICKY
    }

    private fun loadModel(lc: String, name: String): Model {
        val dir = File(filesDir, "model-$lc")
        if (!dir.exists()) {
            say("Descargando modelo de voz (una sola vez)…")
            val zip = File(cacheDir, "m.zip")
            URL("https://alphacephei.com/vosk/models/$name.zip").openStream().use { i -> zip.outputStream().use { i.copyTo(it) } }
            ZipInputStream(zip.inputStream()).use { z ->
                var e = z.nextEntry
                while (e != null) {
                    val rel = e.name.substringAfter('/')
                    if (rel.isNotEmpty()) {
                        val f = File(dir, rel)
                        if (!f.canonicalPath.startsWith(dir.canonicalPath)) throw SecurityException("zip inválido")
                        if (e.isDirectory) f.mkdirs() else { f.parentFile!!.mkdirs(); f.outputStream().use { z.copyTo(it) } }
                    }
                    e = z.nextEntry
                }
            }
            zip.delete()
        }
        return Model(dir.path)
    }

    private fun overlay() {
        val t = TextView(this).apply {
            setTextColor(Color.WHITE); textSize = 20f; gravity = Gravity.CENTER
            setBackgroundColor(0xAA000000.toInt()); setPadding(24, 16, 24, 16)
        }
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
            PixelFormat.TRANSLUCENT
        )
        lp.gravity = Gravity.BOTTOM; lp.y = 250
        getSystemService(WindowManager::class.java).addView(t, lp)
        tv = t
    }

    private fun say(s: String) { ui.post { tv?.text = s } }

    override fun onDestroy() {
        run = false
        rec?.release(); mp?.stop()
        tv?.let { getSystemService(WindowManager::class.java).removeView(it) }
        super.onDestroy()
    }
}
