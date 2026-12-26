package com.subtitulos.live

import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineTransducerModelConfig
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteBuffer
import java.nio.ByteOrder

class JapaneseOfflineAsr(private val service: CaptureService) {
    private val folder = File(service.filesDir, "sherpa-onnx-zipformer-ja-reazonspeech-2024-08-01")
    private val chunkBytes = 32000
    private val pending = ByteArrayOutputStream()
    private val recognizer: OfflineRecognizer

    init {
        installModel()
        val transducer = OfflineTransducerModelConfig.builder()
            .setEncoder(File(folder, "encoder-epoch-99-avg-1.int8.onnx").absolutePath)
            .setDecoder(File(folder, "decoder-epoch-99-avg-1.onnx").absolutePath)
            .setJoiner(File(folder, "joiner-epoch-99-avg-1.int8.onnx").absolutePath)
            .build()
        val model = OfflineModelConfig.builder()
            .setTransducer(transducer)
            .setTokens(File(folder, "tokens.txt").absolutePath)
            .setNumThreads(2)
            .setProvider("cpu")
            .setModelType("transducer")
            .build()
        val featureConfig = FeatureConfig.builder()
            .setSampleRate(16000)
            .setFeatureDim(80)
            .build()
        val config = OfflineRecognizerConfig.builder()
            .setFeatureConfig(featureConfig)
            .setOfflineModelConfig(model)
            .build()
        recognizer = OfflineRecognizer(config)
         service.showDownloadNotification("Idioma Japonés", complete = true)
    }

    private fun installModel() {
        val required = listOf(
            "encoder-epoch-99-avg-1.int8.onnx",
            "decoder-epoch-99-avg-1.onnx",
            "joiner-epoch-99-avg-1.int8.onnx",
            "tokens.txt"
        )
        if (required.all { File(folder, it).isFile && File(folder, it).length() > 0 }) return
        service.updateStatus("Descargando idioma Japonés…")
        service.showDownloadNotification("Descargando idioma Japonés")
        folder.deleteRecursively()
        folder.mkdirs()
        val archive = File(service.cacheDir, "sherpa-ja-reazonspeech.tar.bz2")
        val connection = URL(
            "https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/sherpa-onnx-zipformer-ja-reazonspeech-2024-08-01.tar.bz2"
        ).openConnection() as HttpURLConnection
        connection.connectTimeout = 30000
        connection.readTimeout = 180000
        connection.instanceFollowRedirects = true
        try {
            val code = connection.responseCode
            if (code !in 200..299) throw IllegalStateException("Descarga del modelo japonés fallida: HTTP " + code)
            val total = connection.contentLengthLong
            connection.inputStream.use { input ->
                archive.outputStream().buffered().use { output ->
                    val buffer = ByteArray(32768)
                    var copied = 0L
                    var lastProgress = -1
                    while (true) {
                        val n = input.read(buffer)
                        if (n < 0) break
                        if (n == 0) continue
                        output.write(buffer, 0, n)
                        copied += n
                        if (total > 0) {
                            val percent = ((copied * 100) / total).toInt().coerceIn(0, 100)
                            if (percent != lastProgress) {
                                lastProgress = percent
                                service.showDownloadNotification("Descargando idioma Japonés", percent)
                            }
                        }
                    }
                }
            }
        } finally {
            connection.disconnect()
        }
        try {
            TarArchiveInputStream(
                BufferedInputStream(BZip2CompressorInputStream(BufferedInputStream(archive.inputStream())))
            ).use { tar ->
                var entry = tar.nextTarEntry
                while (entry != null) {
                    val relative = entry.name.substringAfter('/', "")
                    if (relative.isNotBlank()) {
                        val destination = File(folder, relative)
                        if (!destination.canonicalPath.startsWith(folder.canonicalPath + File.separator)) {
                            throw SecurityException("Ruta inválida dentro del modelo japonés")
                        }
                        if (entry.isDirectory) destination.mkdirs()
                        else {
                            destination.parentFile?.mkdirs()
                            destination.outputStream().buffered().use { tar.copyTo(it) }
                        }
                    }
                    entry = tar.nextTarEntry
                }
            }
            check(required.all { File(folder, it).isFile && File(folder, it).length() > 0 }) {
                "El paquete del idioma japonés está incompleto"
            }
            
        } catch (e: Exception) {
            ErrorLog.record(service, "Error al descargar o instalar idioma Japonés", e)
            service.showDownloadNotification("Error al instalar idioma Japonés", complete = true)
            folder.deleteRecursively()
            throw e
        } finally {
            archive.delete()
        }
    }

    @Synchronized
    fun accept(bytes: ByteArray, length: Int): Pair<String, Boolean> {
        if (length <= 0) return Pair("", false)
        pending.write(bytes, 0, length)
        if (pending.size() < chunkBytes) return Pair("", false)
        val all = pending.toByteArray()
        val chunk = all.copyOfRange(0, chunkBytes)
        pending.reset()
        if (all.size > chunkBytes) pending.write(all, chunkBytes, all.size - chunkBytes)
        val count = chunk.size / 2
        val shorts = ShortArray(count)
        ByteBuffer.wrap(chunk).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(shorts)
        val samples = FloatArray(count) { shorts[it] / 32768.0f }
        val stream = recognizer.createStream()
        return try {
            stream.acceptWaveform(samples, 16000)
            recognizer.decode(stream)
            Pair(recognizer.getResult(stream).text.trim(), true)
        } finally {
            stream.release()
        }
    }

    fun close() {
        recognizer.release()
    }
}
