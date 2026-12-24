package com.ibrahim.dublive

import android.content.Context
import android.media.AudioAttributes
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.TranslatorOptions
import org.json.JSONObject
import org.vosk.Model
import org.vosk.Recognizer
import java.io.File
import java.net.URL
import java.util.Locale
import java.util.zip.ZipInputStream
import kotlin.concurrent.thread

/** الوضع المجاني: Vosk ثم ML Kit ثم TextToSpeech */
class FreeEngine(
    private val context: Context,
    private val lang: String,
    private val dub: Boolean,
    private val fixKey: String?,
    private val onStatus: (String) -> Unit,
    private val onText: (String) -> Unit,
    private val onReady: () -> Unit
) {
    private val main = Handler(Looper.getMainLooper())
    private val translator = Translation.getClient(
        TranslatorOptions.Builder().setSourceLanguage(lang).setTargetLanguage("ar").build())
    private var model: Model? = null
    private var recognizer: Recognizer? = null
    private var tts: TextToSpeech? = null
    @Volatile private var closed = false
    @Volatile var paused = false
        set(value) { field = value; if (value) tts?.stop() }
    private val worker = java.util.concurrent.Executors.newSingleThreadExecutor()
    private val history = ArrayDeque<String>()

    private fun deliver(arabic: String) = main.post {
        if (!closed && !paused) {
            onText(arabic)
            tts?.speak(arabic, TextToSpeech.QUEUE_ADD, null, "line")
        }
    }

    private fun process(heard: String) {
        val key = fixKey
        if (key == null) {
            translator.translate(heard).addOnSuccessListener { deliver(it) }
            return
        }
        worker.execute {
            val fixed = Corrector.translate(key, lang, listOf(heard), history.toList())?.first()
            history.addLast(heard)
            if (history.size > 5) history.removeFirst()
            if (fixed != null) deliver(fixed)
            else runCatching { deliver("(دون تصحيح) " + com.google.android.gms.tasks.Tasks.await(translator.translate(heard))) }
        }
    }

    fun prepare() {
        if (dub) tts = TextToSpeech(context) { status ->
            if (status == TextToSpeech.SUCCESS) {
                tts?.language = Locale("ar")
                tts?.setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ASSISTANT).build())
            }
        }
        onStatus("جارٍ تنزيل نماذج اللغة (أول مرة فقط)…")
        translator.downloadModelIfNeeded()
            .addOnSuccessListener { loadSpeechModel() }
            .addOnFailureListener { onStatus("تعذر تنزيل الترجمة: ${it.message}") }
    }

    private fun loadSpeechModel() = thread {
        try {
            val dir = voskModel(context, lang)
            val m = Model(dir.absolutePath)
            val r = Recognizer(m, 16000f)
            synchronized(this) {
                if (closed) { r.close(); m.close() }
                else { model = m; recognizer = r; main.post(onReady) }
            }
        } catch (e: Exception) {
            main.post { onStatus("تعذر تحميل نموذج الصوت: ${e.message}") }
        }
    }

    @Synchronized
    fun feed(buffer: ByteArray, length: Int) {
        val r = recognizer ?: return
        if (r.acceptWaveForm(buffer, length)) {
            val heard = JSONObject(r.result).optString("text")
            if (heard.isNotBlank()) process(heard)
        }
    }

    @Synchronized
    fun close() {
        closed = true
        worker.shutdownNow()
        recognizer?.close(); recognizer = null
        model?.close(); model = null
        tts?.shutdown()
        translator.close()
    }
}

/** ينزل نموذج Vosk عند أول استخدام */
@Synchronized
fun voskModel(context: Context, lang: String): File {
    val name = mapOf("en" to "vosk-model-small-en-us-0.15", "fr" to "vosk-model-small-fr-0.22",
        "es" to "vosk-model-small-es-0.42", "tr" to "vosk-model-small-tr-0.3").getValue(lang)
    val dir = File(context.filesDir, name)
    if (!dir.exists()) download(context, name, dir)
    return dir
}

private fun download(context: Context, name: String, dir: File) {
    val tmp = File(context.cacheDir, "vosk_tmp").apply { deleteRecursively(); mkdirs() }
    ZipInputStream(URL("https://alphacephei.com/vosk/models/$name.zip").openStream()).use { zip ->
        while (true) {
            val entry = zip.nextEntry ?: break
            val out = File(tmp, entry.name)
            require(out.canonicalPath.startsWith(tmp.canonicalPath + File.separator))
            if (entry.isDirectory) out.mkdirs()
            else { out.parentFile?.mkdirs(); out.outputStream().use { zip.copyTo(it) } }
        }
    }
    check(File(tmp, name).renameTo(dir)) { "فشل حفظ النموذج" }
}
