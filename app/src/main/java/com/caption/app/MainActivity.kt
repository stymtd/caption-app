package com.caption.app

import android.content.ContentValues
import android.graphics.Color
import android.media.*
import android.net.Uri
import android.os.Bundle
import android.provider.MediaStore
import android.text.SpannableString
import android.text.style.*
import android.view.WindowManager
import android.widget.*
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.media3.common.Effect
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.effect.*
import androidx.media3.transformer.*
import com.google.common.collect.ImmutableList
import org.json.JSONObject
import org.vosk.Model
import org.vosk.Recognizer
import java.io.File
import java.nio.ByteOrder
import kotlin.concurrent.thread

data class Word(val text: String, val start: Long, val end: Long)

class MainActivity : ComponentActivity() {
    private lateinit var status: TextView
    private lateinit var button: Button
    private lateinit var shorts: CheckBox
    private lateinit var maths: CheckBox
    private lateinit var table: EditText

    private val picker = registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) process(uri)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        shorts = CheckBox(this).apply { text = "YouTube Shorts (9:16)"; isChecked = true }
        maths = CheckBox(this).apply { text = "Maths mode (2 × 1 = 2)" }
        table = EditText(this).apply { hint = "Table number (jaise 2 ya 2-5)" }
        button = Button(this).apply { text = "Video chuno"; setOnClickListener { picker.launch("video/*") } }
        status = TextView(this).apply { textSize = 18f; text = "Video upload karo" }
        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 120, 48, 48)
            addView(shorts); addView(maths); addView(table); addView(button); addView(status)
        })
    }

    private fun show(msg: String) = runOnUiThread { status.text = msg }

    private fun finishWork(msg: String) = runOnUiThread {
        status.text = msg
        button.isEnabled = true
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    private fun process(uri: Uri) {
        button.isEnabled = false
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val useMaths = maths.isChecked
        val useShorts = shorts.isChecked
        val t = table.text.toString().trim()
        if (t.isNotEmpty()) { tableCaptions(uri, t, useShorts); return }
        thread {
            try {
                show("Awaz sun raha hoon...")
                val words = transcribe(uri, useMaths)
                if (words.isEmpty()) finishWork("Koi awaz samajh nahi aayi")
                else runOnUiThread { export(uri, captions(words, useMaths), useShorts) }
            } catch (e: Exception) {
                finishWork("Error: ${e.message}")
            }
        }
    }

    private fun copyAssets(path: String, out: File) {
        val children = assets.list(path) ?: emptyArray()
        if (children.isEmpty()) {
            assets.open(path).use { i -> out.outputStream().use { i.copyTo(it) } }
        } else {
            out.mkdirs()
            children.forEach { copyAssets("$path/$it", File(out, it)) }
        }
    }

    private fun transcribe(uri: Uri, tables: Boolean): List<Word> {
        val dir = File(filesDir, "model")
        val ready = File(filesDir, "model.ok")
        if (!ready.exists()) { copyAssets("model", dir); ready.createNewFile() }

        val ex = MediaExtractor()
        ex.setDataSource(this, uri, null)
        val track = (0 until ex.trackCount).firstOrNull {
            ex.getTrackFormat(it).getString(MediaFormat.KEY_MIME)!!.startsWith("audio/")
        } ?: throw Exception("Video mein audio nahi hai")
        ex.selectTrack(track)
        val format = ex.getTrackFormat(track)
        val codec = MediaCodec.createDecoderByType(format.getString(MediaFormat.KEY_MIME)!!)
        codec.configure(format, null, null, 0)
        codec.start()

        val words = mutableListOf<Word>()
        fun add(json: String) {
            val arr = JSONObject(json).optJSONArray("result") ?: return
            for (i in 0 until arr.length()) {
                val w = arr.getJSONObject(i)
                words.add(Word(w.getString("word"),
                    (w.getDouble("start") * 1e6).toLong(), (w.getDouble("end") * 1e6).toLong()))
            }
        }

        val model = Model(dir.absolutePath)
        var rec: Recognizer? = null
        var channels = 1
        val info = MediaCodec.BufferInfo()
        var inputDone = false
        while (true) {
            if (!inputDone) {
                val i = codec.dequeueInputBuffer(10000)
                if (i >= 0) {
                    val n = ex.readSampleData(codec.getInputBuffer(i)!!, 0)
                    if (n < 0) {
                        codec.queueInputBuffer(i, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                        inputDone = true
                    } else {
                        codec.queueInputBuffer(i, 0, n, ex.sampleTime, 0)
                        ex.advance()
                    }
                }
            }
            val o = codec.dequeueOutputBuffer(info, 10000)
            if (o >= 0) {
                if (info.size > 0) {
                    if (rec == null) {
                        val f = codec.outputFormat
                        channels = f.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                        val sr = f.getInteger(MediaFormat.KEY_SAMPLE_RATE).toFloat()
                        rec = if (tables) Recognizer(model, sr, grammar) else Recognizer(model, sr)
                        rec.setWords(true)
                    }
                    val buf = codec.getOutputBuffer(o)!!
                    buf.position(info.offset)
                    buf.limit(info.offset + info.size)
                    val pcm = buf.order(ByteOrder.nativeOrder()).asShortBuffer()
                    val mono = ShortArray(pcm.remaining() / channels) { pcm.get(it * channels) }
                    if (rec.acceptWaveForm(mono, mono.size)) add(rec.result)
                }
                codec.releaseOutputBuffer(o, false)
                if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
            }
        }
        rec?.let { add(it.finalResult); it.close() }
        model.close(); codec.stop(); codec.release(); ex.release()
        return words.filter { it.text != "[unk]" }
    }

    private val units = listOf("zero", "one", "two", "three", "four", "five", "six", "seven", "eight", "nine",
        "ten", "eleven", "twelve", "thirteen", "fourteen", "fifteen", "sixteen", "seventeen", "eighteen", "nineteen")
    private val tens = listOf("twenty", "thirty", "forty", "fifty", "sixty", "seventy", "eighty", "ninety")
    private val plurals = listOf("ones", "twos", "threes", "fours", "fives", "sixes", "sevens", "eights",
        "nines", "tens", "elevens", "twelves")

    private val grammar by lazy {
        org.json.JSONArray(units + tens + plurals + listOf("times", "into", "are", "is", "za", "equals", "equal", "to", "[unk]")).toString()
    }

    // Returns value and number of words used
    private fun number(w: List<Word>, i: Int): Pair<Int, Int>? {
        val first = w.getOrNull(i)?.text ?: return null
        val u = units.indexOf(first)
        if (u >= 0) return u to 1
        val t = tens.indexOf(first)
        if (t < 0) return null
        val next = units.indexOf(w.getOrNull(i + 1)?.text ?: "")
        return if (next in 1..9) (t + 2) * 10 + next to 2 else (t + 2) * 10 to 1
    }

    // "two ones are two" -> "2 × 1 = 2"
    private fun equation(w: List<Word>, i: Int): Pair<String, Int>? {
        val (a, n) = number(w, i) ?: return null
        var j = i + n
        val b: Int
        val p = plurals.indexOf(w.getOrNull(j)?.text ?: "")
        if (p >= 0) { b = p + 1; j++ }
        else {
            if (w.getOrNull(j)?.text !in listOf("times", "into")) return null
            val x = number(w, j + 1) ?: return null
            b = x.first; j += 1 + x.second
        }
        if (w.getOrNull(j)?.text !in listOf("are", "is", "equals", "equal", "za")) return null
        j++
        if (w.getOrNull(j)?.text == "to") j++
        val c = number(w, j) ?: return null
        return "$a × $b = ${c.first}" to (j + c.second - i)
    }

    private fun captions(w: List<Word>, useMaths: Boolean): List<Word> {
        val out = mutableListOf<Word>()
        var i = 0
        while (i < w.size) {
            val eq = if (useMaths) equation(w, i) else null
            if (eq != null) {
                out.add(Word(eq.first, w[i].start, w[i + eq.second - 1].end))
                i += eq.second
                continue
            }
            var j = i + 1
            while (j < w.size && j - i < 3 && w[j].start - w[j - 1].end < 600000 &&
                !(useMaths && equation(w, j) != null)) j++
            out.add(Word(w.subList(i, j).joinToString(" ") { it.text }, w[i].start, w[j - 1].end))
            i = j
        }
        return out
    }

    private fun tableCaptions(uri: Uri, input: String, useShorts: Boolean) {
        try {
            val n = input.split("-").map { it.trim().toInt() }
            val lines = (n.first()..n.last()).flatMap { a -> (1..10).map { "$a × $it = ${a * it}" } }
            require(lines.isNotEmpty())
            val r = MediaMetadataRetriever()
            r.setDataSource(this, uri)
            val total = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)!!.toLong() * 1000
            r.release()
            val step = total / lines.size
            export(uri, List(lines.size) { i -> Word(lines.subList(i - i % 10, i + 1).joinToString("\n"), i * step, (i + 1) * step - 200001) }, useShorts)
        } catch (e: Exception) {
            finishWork("Table number sahi likho (jaise 2 ya 2-5)")
        }
    }

    private fun export(uri: Uri, list: List<Word>, useShorts: Boolean) {
        status.text = "Captions video par lag rahe hain..."
        val position = OverlaySettings.Builder().setOverlayFrameAnchor(-1f, 0f).setBackgroundFrameAnchor(-0.95f, 0.30f).build()
        val overlay = object : TextOverlay() {
            override fun getText(presentationTimeUs: Long): SpannableString {
                val c = list.firstOrNull { presentationTimeUs >= it.start && presentationTimeUs <= it.end + 200000 }
                    ?: return SpannableString(" ")
                return SpannableString(c.text).apply {
                    setSpan(AbsoluteSizeSpan(48), 0, length, 0)
                    setSpan(ForegroundColorSpan(Color.YELLOW), 0, length, 0)
                    setSpan(BackgroundColorSpan(Color.BLACK), 0, length, 0)
                }
            }
            override fun getOverlaySettings(presentationTimeUs: Long) = position
        }
        val size = if (useShorts)
            Presentation.createForWidthAndHeight(720, 1280, Presentation.LAYOUT_SCALE_TO_FIT)
        else Presentation.createForHeight(720)
        fun button(
            label: String,
            color: Int,
            y: Float,
            animation: Int
        ) = object : TextOverlay() {
            override fun getText(presentationTimeUs: Long): SpannableString {
                val t = presentationTimeUs / 1000000f
                val pulse = if (animation == 0 && kotlin.math.sin(t * 8f) > 0.5f) 23 else 20
                return SpannableString(" $label ").apply {
                    setSpan(AbsoluteSizeSpan(pulse), 0, length, 0)
                    setSpan(ForegroundColorSpan(Color.WHITE), 0, length, 0)
                    setSpan(BackgroundColorSpan(color), 0, length, 0)
                }
            }

            override fun getOverlaySettings(presentationTimeUs: Long): OverlaySettings {
                val t = presentationTimeUs / 1000000f
                val rotation = if (animation == 1) kotlin.math.sin(t * 16f) * 6f else 0f
                val slide = if (animation == 2) minOf(1f, t / 0.7f) else 1f

                return OverlaySettings.Builder()
                    .setOverlayFrameAnchor(1f, -1f)
                    .setBackgroundFrameAnchor(0.78f + (1f - slide) * 0.18f, y)
                    .setRotationDegrees(rotation)
                    .build()
            }
        }

        val like = button("👍 LIKE", Color.rgb(33, 118, 255), -0.48f, 0)
        val subscribe = button("🔔 SUBSCRIBE", Color.rgb(230, 33, 23), -0.68f, 1)
        val share = button("📤 SHARE", Color.rgb(30, 150, 80), -0.88f, 2)

        val video: List<Effect> = listOf(
            size,
            OverlayEffect(ImmutableList.of<TextureOverlay>(overlay, like, subscribe, share))
        )
        val item = EditedMediaItem.Builder(MediaItem.fromUri(uri))
            .setEffects(Effects(listOf(), video)).build()
        val temp = File(cacheDir, "out.mp4")
        temp.delete()
        Transformer.Builder(this)
            .setVideoMimeType(MimeTypes.VIDEO_H264)
            .addListener(object : Transformer.Listener {
                override fun onCompleted(composition: Composition, exportResult: ExportResult) {
                    thread { save(temp) }
                }
                override fun onError(composition: Composition, exportResult: ExportResult,
                                     exportException: ExportException) {
                    finishWork("Error: ${exportException.message}")
                }
            })
            .build()
            .start(item, temp.absolutePath)
    }

    private fun save(file: File) {
        try {
            val values = ContentValues().apply {
                put(MediaStore.Video.Media.DISPLAY_NAME, "caption_${System.currentTimeMillis()}.mp4")
                put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                put(MediaStore.Video.Media.RELATIVE_PATH, "Movies/Captions")
            }
            val dest = contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)!!
            contentResolver.openOutputStream(dest)!!.use { o -> file.inputStream().use { it.copyTo(o) } }
            finishWork("Ho gaya! Gallery mein Movies/Captions dekho")
        } catch (e: Exception) {
            finishWork("Save error: ${e.message}")
        }
    }
}
