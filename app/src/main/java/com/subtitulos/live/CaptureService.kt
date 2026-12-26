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
    "Chino" to Triple("zh", "vosk-model-small-cn-0.22", TranslateLanguage.CHINESE)
)

class CaptureService : Service() {
    @Volatile private var running = false
    private var recorder: AudioRecord? = null
    private var projection: MediaProjection? = null
    private var overlay: TextView? = null
    private var lastText = ""
    private var translatorReady = false
    private val ui = Handler(Looper.getMainLooper())

    override fun onBind(intent: Intent?): IBinder? = null

    @Suppress("DEPRECATION")
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent == null) return START_NOT_STICKY
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel("sub", "Subtítulos", NotificationManager.IMPORTANCE_LOW)
        )
        startForeground(1, Notification.Builder(this, "sub")
            .setContentTitle("Subtítulos Live activos")
            .setSmallIcon(android.R.drawable.ic_btn_speak_now).build(),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)

        val selection = LANGS[intent.getStringExtra("lang") ?: ""] ?: LANGS.values.first()
        val sourceLanguage = selection.third
        val resultCode = intent.getIntExtra("rc", 0)
        val permissionData = intent.getParcelableExtra<Intent>("data") ?: run { stopSelf(); return START_NOT_STICKY }
        val mediaProjection = getSystemService(MediaProjectionManager::class.java)
            .getMediaProjection(resultCode, permissionData)
        projection = mediaProjection
        mediaProjection.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() { stopSelf() }
        }, ui)
        showOverlay()

        val translator = Translation.getClient(
            TranslatorOptions.Builder().setSourceLanguage(sourceLanguage)
                .setTargetLanguage(TranslateLanguage.SPANISH).build()
        )
        showStatus("Preparando traducción…")
        translator.downloadModelIfNeeded(DownloadConditions.Builder().build())
            .addOnSuccessListener { translatorReady = true; showStatus("Modelo listo. Escuchando audio…") }
            .addOnFailureListener { showStatus("No se pudo descargar el traductor: ${it.localizedMessage}") }

        running = true
        thread(name = "audio-transcription") {
            var model: Model? = null
            var recognizer: Recognizer? = null
            try {
                model = Model(loadModel(selection.first, selection.second).absolutePath)
                recognizer = Recognizer(model, 16000f)
                val config = AudioPlaybackCaptureConfiguration.Builder(mediaProjection)
                    .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                    .addMatchingUsage(AudioAttributes.USAGE_GAME)
                    .build()
                val format = AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(16000).setChannelMask(AudioFormat.CHANNEL_IN_MONO).build()
                val minBuffer = AudioRecord.getMinBufferSize(16000, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
                val size = maxOf(minBuffer, 8192)
                val audioRecord = AudioRecord.Builder().setAudioPlaybackCaptureConfig(config)
                    .setAudioFormat(format).setBufferSizeInBytes(size).build()
                recorder = audioRecord
                audioRecord.startRecording()
                showStatus("Escuchando audio interno…")
                val buffer = ByteArray(4096)
                while (running) {
                    val count = audioRecord.read(buffer, 0, buffer.size)
                    if (count <= 0) continue
                    val complete = recognizer.acceptWaveForm(buffer, count)
                    val json = JSONObject(if (complete) recognizer.result else recognizer.partialResult)
                    val spoken = json.optString(if (complete) "text" else "partial").trim()
                    if (spoken.isNotBlank() && spoken != lastText) {
                        lastText = spoken
                        if (translatorReady) {
                            ui.post {
                                translator.translate(spoken)
                                    .addOnSuccessListener { showStatus(it) }
                                    .addOnFailureListener { showStatus("Error de traducción: ${it.localizedMessage}") }
                            }
                        } else showStatus(spoken)
                    }
                }
            } catch (e: Exception) {
                showStatus("Error de audio: ${e.localizedMessage}")
            } finally {
                try { recorder?.stop() } catch (_: Exception) {}
                recorder?.release()
                recorder = null
                recognizer?.close()
                model?.close()
            }
        }
        return START_NOT_STICKY
    }

    private fun loadModel(language: String, modelName: String): File {
        val destination = File(filesDir, "vosk-$language")
        if (File(destination, "am").exists()) return destination
        showStatus("Descargando reconocimiento de voz…")
        val zipFile = File(cacheDir, "$modelName.zip")
        URL("https://alphacephei.com/vosk/models/$modelName.zip").openStream().use { input ->
            zipFile.outputStream().use { output -> input.copyTo(output) }
        }
        val temporary = File(filesDir, "extract-$language")
        temporary.deleteRecursively()
        temporary.mkdirs()
        ZipInputStream(zipFile.inputStream()).use { zip ->
            var entry = zip.nextEntry
            while (entry != null) {
                val relative = entry.name.substringAfter('/', "")
                if (relative.isNotEmpty()) {
                    val output = File(temporary, relative)
                    if (!output.canonicalPath.startsWith(temporary.canonicalPath + File.separator)) {
                        throw SecurityException("Archivo de modelo inválido")
                    }
                    if (entry.isDirectory) output.mkdirs()
                    else { output.parentFile?.mkdirs(); output.outputStream().use { zip.copyTo(it) } }
                }
                entry = zip.nextEntry
            }
        }
        zipFile.delete()
        if (!File(temporary, "am").exists()) throw IllegalStateException("El modelo descargado no es válido")
        destination.deleteRecursively()
        if (!temporary.renameTo(destination)) throw IllegalStateException("No se pudo instalar el modelo")
        return destination
    }

    private fun showOverlay() {
        val text = TextView(this).apply {
            setTextColor(Color.WHITE)
            textSize = 19f
            gravity = Gravity.CENTER
            setBackgroundColor(0xCC101010.toInt())
            setPadding(24, 16, 24, 16)
            text = "Subtítulos Live: iniciando…"
        }
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
            PixelFormat.TRANSLUCENT
        ).apply { gravity = Gravity.BOTTOM; y = 220 }
        getSystemService(WindowManager::class.java).addView(text, params)
        overlay = text
    }

    private fun showStatus(message: String) {
        ui.post { overlay?.text = message }
    }

    override fun onDestroy() {
        running = false
        try { recorder?.stop() } catch (_: Exception) {}
        recorder?.release()
        projection?.stop()
        overlay?.let { getSystemService(WindowManager::class.java).removeView(it) }
        overlay = null
        super.onDestroy()
    }
}
