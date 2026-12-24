package com.ibrahim.dublive

import android.content.Context
import android.media.*
import android.net.Uri
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.TranslatorOptions
import org.json.JSONObject
import org.vosk.Model
import org.vosk.Recognizer
import java.io.ByteArrayOutputStream
import java.nio.ByteOrder
import java.util.Locale

private class Word(val text: String, val start: Double, val end: Double)

/** يحول فيديو من الهاتف إلى ترجمة SRT عربية. يعمل في خيط خلفي. */
fun translateVideo(context: Context, uri: Uri, lang: String, fix: Corrector.Config?, progress: (String) -> Unit, warn: (String) -> Unit): String {
    val translator = Translation.getClient(
        TranslatorOptions.Builder().setSourceLanguage(lang).setTargetLanguage("ar").build())
    try {
        progress("تجهيز النماذج…")
        Tasks.await(translator.downloadModelIfNeeded())
        val words = recognize(context, uri, lang, progress)
        check(words.isNotEmpty()) { "لم يتم التعرف على أي كلام، تأكد من لغة الفيلم" }
        val lines = mutableListOf<MutableList<Word>>()
        for (w in words) {
            val cur = lines.lastOrNull()
            if (cur == null || cur.size >= 12 || w.start - cur.last().end > 0.8 || w.end - cur.first().start > 6)
                lines.add(mutableListOf(w))
            else cur.add(w)
        }
        val source = lines.map { line -> line.joinToString(" ") { it.text } }
        val fixed = arrayOfNulls<String>(source.size)
        if (fix != null) {
            source.indices.chunked(40).forEach { part ->
                progress("تصحيح السياق ${part.first() + 1} من ${source.size}")
                val previous = source.subList(maxOf(0, part.first() - 5), part.first())
                Corrector.translate(fix, lang, part.map { source[it] }, previous)
                    ?.forEachIndexed { i, text -> fixed[part[i]] = text }
            }
            val missed = fixed.count { it == null }
            if (missed > 0) warn("تعذر تصحيح $missed سطر، فتُرجمت دون تصحيح")
        }
        return buildString {
            lines.forEachIndexed { i, line ->
                progress("ترجمة السطر ${i + 1} من ${lines.size}")
                val arabic = fixed[i] ?: Tasks.await(translator.translate(source[i]))
                append("${i + 1}\n${time(line.first().start)} --> ${time(line.last().end)}\n$arabic\n\n")
            }
        }
    } finally {
        translator.close()
    }
}

private fun time(s: Double): String {
    val ms = (s * 1000).toLong()
    return String.format(Locale.US, "%02d:%02d:%02d,%03d", ms / 3600000, ms / 60000 % 60, ms / 1000 % 60, ms % 1000)
}

private fun recognize(context: Context, uri: Uri, lang: String, progress: (String) -> Unit): List<Word> {
    val dir = voskModel(context, lang)
    val extractor = MediaExtractor()
    var codec: MediaCodec? = null
    val words = mutableListOf<Word>()
    try {
        extractor.setDataSource(context, uri, null)
        val index = (0 until extractor.trackCount).firstOrNull {
            extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)!!.startsWith("audio/")
        } ?: error("لا يوجد صوت في الملف")
        val format = extractor.getTrackFormat(index)
        extractor.selectTrack(index)
        val duration = if (format.containsKey(MediaFormat.KEY_DURATION)) format.getLong(MediaFormat.KEY_DURATION) else 0L
        var rate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
        var channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
        val c = MediaCodec.createDecoderByType(format.getString(MediaFormat.KEY_MIME)!!)
        codec = c
        c.configure(format, null, null, 0)
        c.start()
        Model(dir.absolutePath).use { model ->
            Recognizer(model, 16000f).use { rec ->
                rec.setWords(true)
                var offset = -1.0
                fun collect(json: String) {
                    val list = JSONObject(json).optJSONArray("result") ?: return
                    for (i in 0 until list.length()) {
                        val w = list.getJSONObject(i)
                        val base = offset.coerceAtLeast(0.0)
                        words.add(Word(w.getString("word"), base + w.getDouble("start"), base + w.getDouble("end")))
                    }
                }
                val info = MediaCodec.BufferInfo()
                var inputDone = false
                var pos = 0
                var sum = 0L
                var count = 0
                var percent = -1
                while (true) {
                    if (!inputDone) {
                        val i = c.dequeueInputBuffer(10000)
                        if (i >= 0) {
                            val n = extractor.readSampleData(c.getInputBuffer(i)!!, 0)
                            if (n < 0) {
                                c.queueInputBuffer(i, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                inputDone = true
                            } else {
                                c.queueInputBuffer(i, 0, n, extractor.sampleTime, 0)
                                extractor.advance()
                            }
                        }
                    }
                    val o = c.dequeueOutputBuffer(info, 10000)
                    if (o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        rate = c.outputFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                        channels = c.outputFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                        continue
                    }
                    if (o < 0) continue
                    if (info.size > 0) {
                        if (offset < 0) offset = info.presentationTimeUs / 1e6
                        val buf = c.getOutputBuffer(o)!!
                        buf.position(info.offset); buf.limit(info.offset + info.size)
                        val pcm = buf.order(ByteOrder.nativeOrder()).asShortBuffer()
                        val out = ByteArrayOutputStream()
                        while (pcm.remaining() >= channels) {
                            var mono = 0
                            repeat(channels) { mono += pcm.get() }
                            sum += mono / channels; count++
                            pos += 16000
                            if (pos >= rate) {
                                val v = (sum / count).toInt()
                                while (pos >= rate) { out.write(v and 255); out.write(v shr 8 and 255); pos -= rate }
                                sum = 0; count = 0
                            }
                        }
                        val bytes = out.toByteArray()
                        if (bytes.isNotEmpty() && rec.acceptWaveForm(bytes, bytes.size)) collect(rec.result)
                        if (duration > 0) {
                            val p = (info.presentationTimeUs * 100 / duration).toInt()
                            if (p != percent) { percent = p; progress("التعرف على الكلام ${p.coerceIn(0, 100)}%") }
                        }
                    }
                    c.releaseOutputBuffer(o, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
                }
                collect(rec.finalResult)
            }
        }
    } finally {
        codec?.release()
        extractor.release()
    }
    return words
}
