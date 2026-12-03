package music.listening.room

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.LinearGradient
import android.graphics.Shader
import android.graphics.drawable.ClipDrawable
import android.graphics.drawable.LayerDrawable
import android.graphics.drawable.AnimationDrawable
import android.graphics.drawable.ShapeDrawable
import android.os.Build
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.ProgressBar

/** The compact strip subscribes while visible; the save screen supplies its selected transfer. */
internal class PlaylistSaveProgressView(context: Context, private val ui: RoomUi, private val detailed: Boolean = false) :
    LinearLayout(context) {
    private val name = ui.label("", if (detailed) 19f else 14f).apply {
        typeface = ui.headline
        maxLines = if (detailed) 2 else 1
        ellipsize = TextUtils.TruncateAt.END
    }
    private val percent = ui.label("", 14f, ui.secondary)
    private val stage = ui.label("", 14f, ui.secondary).apply {
        maxLines = if (detailed) 2 else 1
        ellipsize = TextUtils.TruncateAt.END
    }
    private fun horizontalBar() = ProgressBar(context, null, android.R.attr.progressBarStyleHorizontal).apply {
        progressDrawable = LayerDrawable(arrayOf(ui.surface(ui.paper),
            ClipDrawable(ui.surface(ui.accent, null), Gravity.START, ClipDrawable.HORIZONTAL))).apply {
            setId(0, android.R.id.background)
            setId(1, android.R.id.progress)
        }
        progressTintList = null
        progressBackgroundTintList = null
    }

    private val encodingMeter = horizontalBar().apply { max = 100 }
    private val meter = horizontalBar().apply {
        if (ui.eInk) {
            // Stripes convey preparation on e-ink without continuous screen refreshes.
            val stripe = ui.dp(6).toFloat()
            val pattern = ShapeDrawable().apply {
                paint.shader = LinearGradient(0f, 0f, stripe, stripe,
                    intArrayOf(ui.rule, ui.rule, ui.paper, ui.paper),
                    floatArrayOf(0f, .5f, .5f, 1f), Shader.TileMode.REPEAT)
            }
            indeterminateDrawable = AnimationDrawable().apply { isOneShot = true; addFrame(pattern, 1) }
        } else indeterminateTintList = ColorStateList.valueOf(ui.accent)
    }
    private var current: PlaylistSaveProgress? = null
    private var subscribed = false
    private val observer: (List<PlaylistSaveProgress>) -> Unit = { render(it.firstOrNull(), (it.size - 1).coerceAtLeast(0)) }

    init {
        visibility = View.GONE
        orientation = VERTICAL
        gravity = Gravity.CENTER_VERTICAL
        val inset = ui.dp(if (detailed) 12 else 8)
        setPadding(inset, ui.dp(if (detailed) 10 else 4), inset, ui.dp(if (detailed) 10 else 4))
        background = ui.surface(if (detailed) ui.card else ui.fog, if (detailed) ui.rule else null)
        addView(ui.row(6).apply {
            addView(name, LayoutParams(0, -2, 1f))
            if (!detailed) addView(percent)
        })
        addView(meter, LayoutParams(-1, ui.dp(if (detailed) 10 else 6)).apply { topMargin = ui.dp(3) })
        addView(ui.row(6).apply {
            addView(stage, LayoutParams(0, -2, 1f))
            addView(encodingMeter, LayoutParams(ui.dp(44), ui.dp(5)))
        }, LayoutParams(-1, -2).apply { topMargin = ui.dp(3) })
        if (!detailed) {
            minimumHeight = ui.dp(48)
            isFocusable = true
            setOnClickListener { current?.detailsIntent(context)?.let(context::startActivity) }
        }
    }

    fun render(save: PlaylistSaveProgress?, others: Int = 0) {
        current = save
        visibility = if (save == null) View.GONE else View.VISIBLE
        if (save == null) return
        val total = save.saveable
        val phase = if (save.queued) "Queued for microSD" else "Saving to microSD"
        val progressName = if (detailed) phase else "$phase · ${save.name}"
        if (name.text != progressName) name.text = progressName
        if (!detailed) {
            val value = "${save.meterValue * 100 / PlaylistSaveProgress.METER_MAX}%"
            if (percent.text != value) percent.text = value
            percent.visibility = if (total != null && total > 0 && !save.queued) View.VISIBLE else View.GONE
        }
        meter.visibility = if (total == 0) View.GONE else View.VISIBLE
        meter.isIndeterminate = total == null
        if (total != null) {
            meter.max = PlaylistSaveProgress.METER_MAX
            meter.progress = save.meterValue
        }
        val encoding = save.encodingPercent
        encodingMeter.visibility = if (encoding == null) View.GONE else View.VISIBLE
        if (encoding != null) {
            encodingMeter.progress = encoding
            encodingMeter.contentDescription = "MP3 conversion progress" + (save.track?.let { " for $it" } ?: "")
        }
        val detail = when {
            save.queued -> "Waiting to start"
            total == null -> "Checking playlist…"
            encoding != null -> "Converting to MP3 · $encoding%" + (save.track?.let { " · $it" } ?: "")
            save.track != null -> "Working on ${save.track}"
            else -> "Preparing MP3s…"
        }
        val stageText = if (!detailed && others > 0) "+$others queued · $detail" else detail
        if (stage.text != stageText) stage.text = stageText
        meter.contentDescription = "Playlist save progress for ${save.name}"
        if (Build.VERSION.SDK_INT >= 30) meter.stateDescription =
            if (total == null) detail else "${save.ready} of $total MP3s verified"
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        subscribe(windowVisibility == View.VISIBLE)
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        if (isAttachedToWindow) subscribe(visibility == View.VISIBLE)
    }

    override fun onDetachedFromWindow() {
        subscribe(false)
        super.onDetachedFromWindow()
    }

    private fun subscribe(active: Boolean) {
        if (detailed || subscribed == active) return
        subscribed = active
        if (active) PlaylistSaveTransfers.observe(observer) else PlaylistSaveTransfers.remove(observer)
    }
}
