package com.thambling.cinematic

import android.content.ContentValues
import android.graphics.*
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.view.MotionEvent
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.*
import androidx.activity.ComponentActivity
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.media3.common.*
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.*
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.transformer.*
import androidx.media3.ui.PlayerView
import com.google.android.gms.tasks.Tasks
import com.google.common.collect.ImmutableList
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.label.ImageLabeling
import com.google.mlkit.vision.label.defaults.ImageLabelerOptions
import java.io.File
import kotlin.math.max
import kotlin.math.min

@androidx.annotation.OptIn(UnstableApi::class)
class MainActivity : ComponentActivity() {

    class Look(val name: String, val sat: Float, val con: Float, val fade: Float,
               val sh: FloatArray, val hi: FloatArray)

    private val looks = listOf(
        Look("Original", 1f, 1f, 0f, floatArrayOf(0f, 0f, 0f), floatArrayOf(0f, 0f, 0f)),
        Look("Teal & Orange", 1.15f, 1.12f, .02f, floatArrayOf(-.04f, .01f, .06f), floatArrayOf(.07f, .02f, -.06f)),
        Look("Noir", 0f, 1.3f, .02f, floatArrayOf(0f, 0f, 0f), floatArrayOf(0f, 0f, 0f)),
        Look("Warm Film", .9f, 1.08f, .05f, floatArrayOf(.02f, .01f, -.01f), floatArrayOf(.06f, .03f, -.04f)),
        Look("Cold Thriller", .8f, 1.15f, .03f, floatArrayOf(-.03f, 0f, .05f), floatArrayOf(-.02f, .01f, .04f))
    )
    private var look = looks[1]
    private var strength = .8f
    private var bars = true
    private var vignette = true
    private var blurMode = 0
    private var blurStrength = .5f
    private val blurChips = mutableListOf<Button>()
    private var dslrOn = false
    private var aperture = .6f
    private var tapU = .5f
    private var tapV = .5f
    private var uri: Uri? = null
    private var vw = 1920
    private var vh = 1080
    private lateinit var player: ExoPlayer
    private lateinit var status: TextView
    private val chips = mutableListOf<Button>()
    private val handler = Handler(Looper.getMainLooper())

    private val picker = registerForActivityResult(ActivityResultContracts.PickVisualMedia()) { u ->
        if (u != null) load(u)
    }

    // ---------- Effects ----------
    private fun cube(): SingleColorLut {
        val n = 17
        val c = Array(n) { Array(n) { IntArray(n) } }
        for (r in 0 until n) for (g in 0 until n) for (b in 0 until n) {
            val rgb = floatArrayOf(r / (n - 1f), g / (n - 1f), b / (n - 1f))
            val lum = .299f * rgb[0] + .587f * rgb[1] + .114f * rgb[2]
            val shw = (1 - lum) * (1 - lum)
            val hiw = lum * lum
            val o = IntArray(3)
            for (i in 0..2) {
                var v = lum + (rgb[i] - lum) * look.sat
                v += look.sh[i] * shw + look.hi[i] * hiw
                v = (v - .5f) * look.con + .5f
                v = v * (1 - look.fade) + look.fade * .2f
                v = rgb[i] + (v - rgb[i]) * strength
                o[i] = (v.coerceIn(0f, 1f) * 255f + .5f).toInt()
            }
            c[r][g][b] = (0xFF shl 24) or (o[0] shl 16) or (o[1] shl 8) or o[2]
        }
        return SingleColorLut.createFromCube(c)
    }

    private fun overlay(): BitmapOverlay? {
        if (!bars && !vignette) return null
        val (ow, oh) = blurOutSize(if (dslrOn) 0 else blurMode, vw, vh)
        val s = min(1f, 1280f / max(ow, oh))
        val w = (ow * s).toInt().coerceAtLeast(2)
        val h = (oh * s).toInt().coerceAtLeast(2)
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val cv = Canvas(bmp)
        val p = Paint(Paint.ANTI_ALIAS_FLAG)
        if (vignette) {
            p.shader = RadialGradient(w / 2f, h / 2f, max(w, h) * .72f,
                intArrayOf(0, 0, 0xB0000000.toInt()), floatArrayOf(0f, .5f, 1f), Shader.TileMode.CLAMP)
            cv.drawRect(0f, 0f, w.toFloat(), h.toFloat(), p)
            p.shader = null
        }
        if (bars && w > h) {
            val bh = ((h - w / 2.39f) / 2f).coerceAtLeast(0f)
            p.color = Color.BLACK
            cv.drawRect(0f, 0f, w.toFloat(), bh, p)
            cv.drawRect(0f, h - bh, w.toFloat(), h.toFloat(), p)
        }
        return BitmapOverlay.createStaticBitmapOverlay(bmp)
    }

    private fun effects(): List<Effect> {
        val l = mutableListOf<Effect>()
        if (dslrOn) l.add(DslrEffect(tapU, tapV, aperture))
        else if (blurMode != 0) l.add(BlurEffect(blurMode, blurStrength))
        if (look.name != "Original") l.add(cube())
        overlay()?.let { l.add(OverlayEffect(ImmutableList.of<TextureOverlay>(it))) }
        return l
    }

    private fun refresh() {
        if (uri != null) player.setVideoEffects(effects())
        chips.forEachIndexed { i, b -> b.alpha = if (looks[i] === look) 1f else .5f }
        blurChips.forEachIndexed { i, b -> b.alpha = if (i == blurMode) 1f else .5f }
    }

    // ---------- AI auto look ----------
    private fun decideLook(names: List<String>, lum: Double): Look {
        fun has(vararg k: String) = names.any { n -> k.any { n.contains(it) } }
        val name = when {
            has("black and white", "monochrome") -> "Noir"
            lum < 0.25 || has("night", "darkness", "neon", "skyscraper", "city") -> "Cold Thriller"
            has("sunset", "sunrise", "beach", "sand", "desert", "autumn", "fire", "dusk") -> "Warm Film"
            else -> "Teal & Orange"
        }
        return looks.first { it.name == name }
    }

    private fun autoLook() {
        val u = uri ?: run { Toast.makeText(this, "Choose a video first", Toast.LENGTH_SHORT).show(); return }
        status.text = "AI is analysing the scene…"
        Thread {
            try {
                val m = MediaMetadataRetriever()
                m.setDataSource(this, u)
                val durUs = (m.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L) * 1000L
                val bmp = m.getFrameAtTime(durUs / 2, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                m.release()
                if (bmp == null) throw IllegalStateException("no frame")
                val h = (256f * bmp.height / bmp.width).toInt().coerceAtLeast(1)
                val small = Bitmap.createScaledBitmap(bmp, 256, h, true)
                val px = IntArray(small.width * small.height)
                small.getPixels(px, 0, small.width, 0, 0, small.width, small.height)
                var sum = 0.0
                for (p in px) sum += (0.299 * Color.red(p) + 0.587 * Color.green(p) + 0.114 * Color.blue(p)) / 255.0
                val lum = sum / px.size
                val labels = Tasks.await(ImageLabeling.getClient(ImageLabelerOptions.DEFAULT_OPTIONS)
                    .process(InputImage.fromBitmap(small, 0)))
                val names = labels.filter { it.confidence > 0.55f }.map { it.text.lowercase() }
                val pick = decideLook(names, lum)
                runOnUiThread {
                    look = pick
                    refresh()
                    status.text = "AI picked: ${pick.name} (${names.take(3).joinToString()})"
                }
            } catch (e: Exception) {
                runOnUiThread { status.text = "Auto look failed: ${e.message}" }
            }
        }.start()
    }

    // ---------- Load / Export ----------
    private fun load(u: Uri) {
        uri = u
        try {
            val m = MediaMetadataRetriever()
            m.setDataSource(this, u)
            var w = m.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 1920
            var h = m.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 1080
            val rot = m.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
            if (rot == 90 || rot == 270) { val t = w; w = h; h = t }
            vw = w; vh = h
            m.release()
        } catch (_: Exception) {}
        player.setMediaItem(MediaItem.fromUri(u))
        player.setVideoEffects(effects())
        player.repeatMode = Player.REPEAT_MODE_ALL
        player.prepare()
        player.playWhenReady = true
        status.text = "Preview ready. Pick a look, then Export."
    }

    private fun export() {
        val u = uri ?: run { Toast.makeText(this, "Choose a video first", Toast.LENGTH_SHORT).show(); return }
        player.pause()
        val out = File(cacheDir, "cin_${System.currentTimeMillis()}.mp4")
        val item = EditedMediaItem.Builder(MediaItem.fromUri(u))
            .setEffects(Effects(emptyList(), effects())).build()
        val t = Transformer.Builder(this)
            .setVideoMimeType(MimeTypes.VIDEO_H264)
            .addListener(object : Transformer.Listener {
                override fun onCompleted(composition: Composition, exportResult: ExportResult) {
                    saveToGallery(out)
                    status.text = "Saved to Movies/CinematicStudio ✔"
                }
                override fun onError(composition: Composition, exportResult: ExportResult, exportException: ExportException) {
                    status.text = "Export failed: ${exportException.message}"
                }
            }).build()
        t.start(item, out.absolutePath)
        val holder = ProgressHolder()
        val poll = object : Runnable {
            override fun run() {
                if (t.getProgress(holder) != Transformer.PROGRESS_STATE_NOT_STARTED &&
                    t.getProgress(holder) != Transformer.PROGRESS_STATE_UNAVAILABLE) {
                    status.text = "Exporting… ${holder.progress}%"
                }
                if (!out.exists() || status.text.startsWith("Exporting") || status.text.startsWith("Preview")) {
                    handler.postDelayed(this, 400)
                }
            }
        }
        status.text = "Exporting… 0%"
        handler.postDelayed(poll, 400)
    }

    private fun saveToGallery(src: File) {
        val v = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, "Cinematic_${System.currentTimeMillis()}.mp4")
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            put(MediaStore.Video.Media.RELATIVE_PATH, "Movies/CinematicStudio")
        }
        val dst = contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, v) ?: return
        contentResolver.openOutputStream(dst)?.use { o -> src.inputStream().use { it.copyTo(o) } }
        src.delete()
    }

    // ---------- UI ----------
    override fun onCreate(s: Bundle?) {
        super.onCreate(s)
        player = ExoPlayer.Builder(this).build()
        val d = resources.displayMetrics.density
        fun px(i: Int) = (i * d).toInt()
        fun white(t: String) = TextView(this).apply { text = t; setTextColor(Color.WHITE) }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.BLACK)
            setPadding(px(12), px(40), px(12), px(12))
        }
        val pv = PlayerView(this)
        pv.player = player
        pv.useController = false
        pv.setOnTouchListener { view, e ->
            if (e.action == MotionEvent.ACTION_UP && uri != null) {
                val sc = min(view.width.toFloat() / vw, view.height.toFloat() / vh)
                val dw = vw * sc
                val dh = vh * sc
                val ox = (view.width - dw) / 2f
                val oy = (view.height - dh) / 2f
                tapU = ((e.x - ox) / dw).coerceIn(0f, 1f)
                tapV = ((e.y - oy) / dh).coerceIn(0f, 1f)
                status.text = "Subject selected: it will be tracked"
                refresh()
            }
            true
        }
        root.addView(pv, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))

        val row = LinearLayout(this)
        looks.forEach { lk ->
            val b = Button(this).apply { text = lk.name; isAllCaps = false
                setOnClickListener { look = lk; refresh() } }
            chips.add(b); row.addView(b)
        }
        root.addView(HorizontalScrollView(this).apply { addView(row) })

        val blurRow = LinearLayout(this)
        listOf("No blur", "Person focus", "Fill 16:9", "Fill 21:9").forEachIndexed { i, n ->
            val b = Button(this).apply { text = n; isAllCaps = false
                setOnClickListener { blurMode = i; refresh() } }
            blurChips.add(b); blurRow.addView(b)
        }
        root.addView(HorizontalScrollView(this).apply { addView(blurRow) })
        root.addView(white("Blur strength"))
        root.addView(SeekBar(this).apply {
            max = 100; progress = 50
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, p: Int, u: Boolean) {}
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) { blurStrength = progress / 100f; refresh() }
            })
        })

        root.addView(CheckBox(this).apply {
            text = "DSLR bokeh + subject tracking (tap the video to pick the subject)"
            setTextColor(Color.WHITE)
            setOnCheckedChangeListener { _, c -> dslrOn = c; if (c) blurMode = 0; refresh() }
        })
        root.addView(white("DSLR aperture (blur amount)"))
        root.addView(SeekBar(this).apply {
            max = 100; progress = 60
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, p: Int, u: Boolean) {}
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) { aperture = progress / 100f; refresh() }
            })
        })

        root.addView(white("Look intensity"))
        root.addView(SeekBar(this).apply {
            max = 100; progress = 80
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, p: Int, u: Boolean) {}
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) { strength = progress / 100f; refresh() }
            })
        })

        val toggles = LinearLayout(this)
        toggles.addView(CheckBox(this).apply { text = "Cinematic bars (2.39:1)"; isChecked = true
            setTextColor(Color.WHITE); setOnCheckedChangeListener { _, c -> bars = c; refresh() } })
        toggles.addView(CheckBox(this).apply { text = "Vignette"; isChecked = true
            setTextColor(Color.WHITE); setOnCheckedChangeListener { _, c -> vignette = c; refresh() } })
        root.addView(toggles)

        val btns = LinearLayout(this)
        btns.addView(Button(this).apply { text = "Choose video"
            setOnClickListener { picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.VideoOnly)) } },
            LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        btns.addView(Button(this).apply { text = "Auto look (AI)"; isAllCaps = false; setOnClickListener { autoLook() } },
            LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        btns.addView(Button(this).apply { text = "Export"; setOnClickListener { export() } },
            LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        root.addView(btns)

        status = white("Choose a video to start")
        root.addView(status)
        setContentView(root)
        refresh()
    }

    override fun onDestroy() { player.release(); super.onDestroy() }
}
