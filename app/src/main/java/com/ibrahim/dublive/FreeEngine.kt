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
    private val fix: Corrector.Config?,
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
    @Volatile private var delivered = false
    // ترجمة فورية للكلام قبل انتهاء الجملة
    @Volatile private var segment = 0
    private val instant = context.getSharedPreferences("cfg", Context.MODE_PRIVATE).getBoolean("instant", false)
    @Volatile private var translating = false
    private var lastCount = 0
    private var lastSegment = -1
    private var previousLine = ""

    private fun live(partial: String) {
        if (lastSegment != segment) { lastSegment = segment; lastCount = 0 }
        val count = partial.split(" ").size
        if (translating || count < lastCount + 3) return // تحديث كل 3 كلمات ليبقى السطر ثابتاً
        translating = true
        lastCount = count
        val current = segment
        translator.translate(partial)
            .addOnSuccessListener {
                if (!closed && !paused && current == segment) {
                    delivered = true
                    onText(if (previousLine.isEmpty()) it else "$previousLine\n$it")
                }
            }
            .addOnCompleteListener { translating = false }
    }

    private val history = ArrayDeque<String>()

    private fun deliver(arabic: String) = main.post {
        if (!closed && !paused) {
            delivered = true
            previousLine = arabic.takeLast(70)
            onText(arabic)
            tts?.speak(arabic, TextToSpeech.QUEUE_ADD, null, "line")
        }
    }

    private fun process(heard: String) {
        val config = fix
        if (config == null) {
            translator.translate(heard).addOnSuccessListener { deliver(it) }
                .addOnFailureListener { deliver("تعذرت الترجمة: ${it.message}") }
            return
        }
        worker.execute {
            val fixed = Corrector.translate(config, lang, listOf(heard), history.toList())?.first()
            history.addLast(heard)
            if (history.size > 5) history.removeFirst()
            if (fixed != null) deliver(fixed)
            else runCatching { deliver("(دون تصحيح) " + com.google.android.gms.tasks.Tasks.await(translator.translate(heard))) }
        }
    }

    fun prepare() {
        if (dub) tts = TextToSpeech(context) { status ->
            if (status == TextToSpeech.SUCCESS) {
                val result = tts?.setLanguage(Locale("ar"))
                if (result == TextToSpeech.LANG_MISSING_DATA || result == TextToSpeech.LANG_NOT_SUPPORTED)
                    android.widget.Toast.makeText(context, "الصوت العربي غير مثبت، ثبته من إعدادات تحويل النص إلى كلام", 1).show()
                tts?.setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ASSISTANT).build())
            }
        }
        onStatus("جارٍ التجهيز…")
        translator.downloadModelIfNeeded()
            .addOnSuccessListener { loadSpeechModel() }
            .addOnFailureListener { onStatus("تعذر تنزيل الترجمة: ${it.message}") }
    }

    private fun loadSpeechModel() = thread {
        try {
            val dir = voskModel(context, lang) { mb -> main.post { if (!closed) onStatus("تنزيل نموذج الصوت: $mb MB") } }
            main.post { if (!closed) onStatus("جارٍ تحميل النموذج…") }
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
            if (heard.isNotBlank()) { segment++; process(heard) }
        } else {
            val partial = JSONObject(r.partialResult).optString("partial")
            // لا تنتظر توقف المتحدث عند طول الكلام
            if (partial.split(" ").size >= if (instant) 12 else 22) {
                val heard = JSONObject(r.finalResult).optString("text")
                if (heard.isNotBlank()) { segment++; process(heard) }
            } else if (instant) live(partial)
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

private val modelLock = Any()
@Volatile private var modelProgress: (Long) -> Unit = {}

/** ينزل نموذج Vosk عند أول استخدام */
fun voskModel(context: Context, lang: String, onMb: (Long) -> Unit = {}): File {
    val accurate = lang == "en" && context.getSharedPreferences("cfg", Context.MODE_PRIVATE).getBoolean("accurate", false)
    val name = if (accurate) "vosk-model-en-us-0.22-lgraph" else mapOf("en" to "vosk-model-small-en-us-0.15", "fr" to "vosk-model-small-fr-0.22",
        "es" to "vosk-model-small-es-0.42", "tr" to "vosk-model-small-tr-0.3").getValue(lang)
    val dir = File(context.filesDir, name)
    modelProgress = onMb // آخر طلب يستلم العداد حتى أثناء تنزيل سابق
    synchronized(modelLock) {
        if (!dir.exists()) download(context, name, dir) { modelProgress(it) }
    }
    return dir
}

private fun download(context: Context, name: String, dir: File, onMb: (Long) -> Unit) {
    val tmp = File(context.cacheDir, "vosk_tmp").apply { deleteRecursively(); mkdirs() }
    val connection = URL("https://alphacephei.com/vosk/models/$name.zip").openConnection()
    connection.connectTimeout = 20000
    connection.readTimeout = 30000
    var total = 0L
    var shown = -1L
    val counted = object : java.io.FilterInputStream(connection.getInputStream()) {
        override fun read(b: ByteArray, off: Int, len: Int): Int {
            val n = super.read(b, off, len)
            if (n > 0) {
                total += n
                val mb = total / 1_000_000
                if (mb != shown) { shown = mb; onMb(mb) }
            }
            return n
        }
    }
    ZipInputStream(counted).use { zip ->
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
