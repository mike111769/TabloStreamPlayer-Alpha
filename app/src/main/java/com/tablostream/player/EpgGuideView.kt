package com.tablostream.player

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.view.KeyEvent
import android.view.View
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

internal data class GuideViewPosition(
    val channelId: String?,
    val selectedRow: Int,
    val firstVisibleRow: Int,
    val selectedTimeMs: Long
)

internal data class PreparedGuideData(
    val channels: List<OtaChannel>,
    val airings: List<ProgramAiring>,
    val airingsByChannel: Map<String, List<ProgramAiring>>,
    val matchedAirings: Int,
    val scheduleStartMs: Long,
    val scheduleEndMs: Long
)

/**
 * Full-width, remote-first EPG. Its channel column and logo dimensions follow TabloView TV's guide,
 * without copying its left navigation rail. The complete cached schedule stays in memory while
 * pages are navigated, so guide browsing never needs a network request.
 */
internal class EpgGuideView(context: Context) : View(context) {
    var onSelectedChannel: ((OtaChannel) -> Unit)? = null
    var onSelectedProgramChanged: ((OtaChannel, ProgramAiring?) -> Unit)? = null
    var onSelectFutureProgram: ((OtaChannel, ProgramAiring) -> Unit)? = null
    var onOpenSidebar: (() -> Unit)? = null

    private val imageCache = GuideImageCache(context)
    private var channels: List<OtaChannel> = emptyList()
    private var airings: List<ProgramAiring> = emptyList()
    private var airingsByChannel: Map<String, List<ProgramAiring>> = emptyMap()
    private var scheduleStartMs: Long = Long.MAX_VALUE
    private var scheduleEndMs: Long = Long.MIN_VALUE
    private var firstVisibleRow = 0
    private var selectedRow = 0
    private var selectedTimeMs = System.currentTimeMillis()
    private var rowHeight = dp(70f)
    private var leftWidth = dp(220f)
    private var headerHeight = dp(52f)
    private var pixelsPerHour = dp(300f)
    private var lastNotifiedProgramPath: String? = null
    private var lastNotifiedChannelId: String? = null

    private val backgroundPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xff0b0d12.toInt() }
    private val headerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xff0b0d12.toInt() }
    private val channelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xff0b0d12.toInt() }
    private val cellPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xff161a23.toInt() }
    private val altCellPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xff161a23.toInt() }
    private val selectedPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xffffffff.toInt()
        style = Paint.Style.STROKE
        strokeWidth = dp(3f)
    }
    private val separatorPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xff1f2430.toInt()
        strokeWidth = dp(1f)
    }
    private val nowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xffef4c4c.toInt()
        strokeWidth = dp(3f)
    }
    private val titlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xfff2f4f8.toInt()
        textSize = dp(25f)
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    }
    private val subtitlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xff9aa3b5.toInt()
        textSize = dp(19f)
    }
    private val timePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xff9aa3b5.toInt()
        textSize = dp(18f)
    }
    private val numberPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xfff2f4f8.toInt()
        textSize = dp(25f)
        typeface = Typeface.create("sans-serif", Typeface.BOLD)
    }
    private val headerTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xfff2f4f8.toInt()
        textSize = dp(20f)
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    }
    private val logoFallbackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xff9aa3b5.toInt()
        textSize = dp(17f)
        textAlign = Paint.Align.CENTER
        typeface = Typeface.DEFAULT_BOLD
    }
    private val progressPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xff5b8cff.toInt() }
    private val nowCellPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xff1f2430.toInt() }
    private val focusedCellPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xff2c3445.toInt() }
    private val timeFormat = SimpleDateFormat("h:mm a", Locale.getDefault())
    private val compactTimeFormat = SimpleDateFormat("h:mma", Locale.getDefault())

    init {
        isFocusable = true
        isFocusableInTouchMode = true
        setBackgroundColor(backgroundPaint.color)
    }

    fun submitPrepared(prepared: PreparedGuideData) {
        channels = prepared.channels
        airings = prepared.airings
        airingsByChannel = prepared.airingsByChannel
        scheduleStartMs = prepared.scheduleStartMs
        scheduleEndMs = prepared.scheduleEndMs
        DiagnosticLogger.log("GUIDE", "GRID_DATA_SUBMITTED",
            "channels=${channels.size} airings=${airings.size} channelMatchedAirings=${prepared.matchedAirings}")

        rowHeight = max(dp(58f), width * ROW_HEIGHT_FRACTION)
        leftWidth = width * CHANNEL_COLUMN_FRACTION
        headerHeight = max(dp(42f), width * HEADER_HEIGHT_FRACTION)
        pixelsPerHour = max(dp(260f), width * PIXELS_PER_HOUR_FRACTION)

        firstVisibleRow = firstVisibleRow.coerceIn(0, max(0, channels.size - visibleRows()))
        selectedRow = selectedRow.coerceIn(0, max(0, channels.lastIndex))
        if (channels.isNotEmpty()) selectedTimeMs = clampToCachedSchedule(selectedTimeMs)
        lastNotifiedProgramPath = null
        lastNotifiedChannelId = null
        refreshChannelArtwork()
        notifySelectedProgram()
        invalidate()
    }

    /** Retry any missing remote artwork after connectivity returns. Cached images are skipped. */
    fun refreshChannelArtwork() {
        imageCache.prefetch(channels.map(OtaChannel::logoUrl)) { postInvalidate() }
    }

    fun moveChannelPage(direction: Int) {
        if (channels.isEmpty()) return
        val pageSize = visibleRows()
        firstVisibleRow = (firstVisibleRow + direction * pageSize).coerceIn(0, max(0, channels.size - pageSize))
        selectedRow = firstVisibleRow
        notifySelectedProgram()
        invalidate()
    }

    /** Move the visible six-hour window without discarding the complete in-memory schedule. */
    fun moveTime(direction: Int) {
        if (direction == 0) return
        selectedTimeMs = clampToCachedSchedule(selectedTimeMs + direction * PAGE_HOURS * HOUR_MS)
        notifySelectedProgram()
        invalidate()
    }

    fun moveDay(direction: Int) {
        if (direction == 0) return
        selectedTimeMs = clampToCachedSchedule(selectedTimeMs + direction * DAY_MS)
        notifySelectedProgram()
        invalidate()
    }

    fun selectedChannel(): OtaChannel? = channels.getOrNull(selectedRow)

    fun selectChannel(direction: Int) {
        if (channels.isEmpty()) return
        selectedRow = (selectedRow + direction).coerceIn(0, channels.lastIndex)
        if (selectedRow < firstVisibleRow) firstVisibleRow = selectedRow
        if (selectedRow >= firstVisibleRow + visibleRows()) {
            firstVisibleRow = selectedRow - visibleRows() + 1
        }
        notifySelectedProgram()
        invalidate()
    }

    fun selectedProgram(): ProgramAiring? =
        selectedChannel()?.let { channel -> airingAt(channel.identifier, selectedTimeMs) }

    fun capturePosition(): GuideViewPosition = GuideViewPosition(
        channelId = selectedChannel()?.identifier,
        selectedRow = selectedRow,
        firstVisibleRow = firstVisibleRow,
        selectedTimeMs = selectedTimeMs
    )

    fun restorePosition(position: GuideViewPosition) {
        selectedTimeMs = clampToCachedSchedule(position.selectedTimeMs)
        val channelIndex = position.channelId?.let { id ->
            channels.indexOfFirst { it.identifier == id }.takeIf { it >= 0 }
        }
        selectedRow = (channelIndex ?: position.selectedRow).coerceIn(0, max(0, channels.lastIndex))
        val maxFirstRow = max(0, channels.size - visibleRows())
        firstVisibleRow = position.firstVisibleRow.coerceIn(0, maxFirstRow)
        if (selectedRow < firstVisibleRow) firstVisibleRow = selectedRow
        if (selectedRow >= firstVisibleRow + visibleRows()) {
            firstVisibleRow = (selectedRow - visibleRows() + 1).coerceAtMost(maxFirstRow)
        }
        notifySelectedProgram()
        invalidate()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }

    override fun onSizeChanged(width: Int, height: Int, oldWidth: Int, oldHeight: Int) {
        super.onSizeChanged(width, height, oldWidth, oldHeight)
        if (width > 0 && height > 0) {
            leftWidth = width * CHANNEL_COLUMN_FRACTION
            rowHeight = max(dp(58f), width * ROW_HEIGHT_FRACTION)
            headerHeight = max(dp(42f), width * HEADER_HEIGHT_FRACTION)
            pixelsPerHour = max(dp(260f), width * PIXELS_PER_HOUR_FRACTION)
            titlePaint.textSize = max(dp(16f), width * TITLE_TEXT_FRACTION)
            subtitlePaint.textSize = max(dp(13f), width * SUBTITLE_TEXT_FRACTION)
            timePaint.textSize = max(dp(14f), width * TIME_TEXT_FRACTION)
            numberPaint.textSize = max(dp(19f), width * NUMBER_TEXT_FRACTION)
            headerTextPaint.textSize = max(dp(15f), width * HEADER_TEXT_FRACTION)
            logoFallbackPaint.textSize = max(dp(13f), width * LOGO_TEXT_FRACTION)
            DiagnosticLogger.log("GUIDE", "GRID_VIEWPORT",
                "widthPx=$width heightPx=$height density=${resources.displayMetrics.density} " +
                    "rowHeightPx=$rowHeight channelColumnPx=$leftWidth logoTargetPx=${width * LOGO_IMAGE_WIDTH_FRACTION}")
        }
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        canvas.drawColor(backgroundPaint.color)
        drawTimeScale(canvas)
        if (channels.isEmpty()) {
            drawCentered(canvas, "Sign in to Tablo or restore the saved guide", height / 2f)
            return
        }
        if (airings.isEmpty()) drawCentered(canvas, "No cached program listings are available", height / 2f)

        val count = visibleRows()
        val now = System.currentTimeMillis()
        val right = width.toFloat()
        for (slot in 0 until count) {
            val channelIndex = firstVisibleRow + slot
            val channel = channels.getOrNull(channelIndex) ?: break
            val top = headerHeight + slot * rowHeight
            val bottom = top + rowHeight
            canvas.drawRect(0f, top, leftWidth, bottom, channelPaint)
            canvas.drawRect(leftWidth, top, right, bottom, backgroundPaint)
            canvas.drawLine(0f, bottom, right, bottom, separatorPaint)

            val number = if (channel.major > 0) "${channel.major}.${channel.minor}" else "—"
            val baseline = top + rowHeight * 0.58f
            canvas.drawText(number, width * 0.006f, baseline, numberPaint)
            drawChannelLogo(canvas, channel, top)

            val rowAirings = airingsByChannel[channel.identifier].orEmpty()
            var visibleCells = 0
            rowAirings.forEachIndexed { airingIndex, airing ->
                if (airing.endMs <= timelineStartMs() || airing.startMs >= timelineEndMs()) return@forEachIndexed
                val x1 = leftWidth + ((airing.startMs - timelineStartMs()).toFloat() / HOUR_MS) * pixelsPerHour
                val x2 = leftWidth + ((airing.endMs - timelineStartMs()).toFloat() / HOUR_MS) * pixelsPerHour
                val cell = RectF(max(leftWidth, x1) + dp(2f), top + dp(4f),
                    min(right, x2) - dp(2f), bottom - dp(4f))
                if (cell.width() <= dp(18f)) return@forEachIndexed
                visibleCells++
                val isSelected = channelIndex == selectedRow &&
                    selectedTimeMs >= airing.startMs && selectedTimeMs < airing.endMs
                val isNow = airing.startMs <= now && now < airing.endMs
                val paint = when {
                    isSelected -> focusedCellPaint
                    isNow -> nowCellPaint
                    else -> cellPaint
                }
                canvas.drawRoundRect(cell, dp(5f), dp(5f), paint)
                if (isSelected) canvas.drawRoundRect(cell, dp(5f), dp(5f), selectedPaint)

                val textLeft = cell.left + dp(10f)
                val textRight = cell.right - dp(8f)
                val textWidth = textRight - textLeft
                if (textWidth > dp(48f)) {
                    canvas.save()
                    canvas.clipRect(textLeft, cell.top + dp(3f), textRight, cell.bottom - dp(3f))
                    val titleBaseline = cell.top + rowHeight * 0.34f
                    canvas.drawText(ellipsize(airing.title, textWidth, titlePaint), textLeft, titleBaseline, titlePaint)
                    val secondary = normalizeGuideText(airing.subtitle).ifBlank {
                        normalizeGuideText(airing.description)
                    }
                    if (secondary.isNotBlank() && textWidth > dp(100f)) {
                        canvas.drawText(ellipsize(secondary, textWidth, subtitlePaint),
                            textLeft, titleBaseline + subtitlePaint.textSize * 1.18f, subtitlePaint)
                    }
                    canvas.restore()
                }
                if (airing.startMs <= now && now < airing.endMs) {
                    val progress = ((now - airing.startMs).toFloat() / airing.durationMs.coerceAtLeast(1L)).coerceIn(0f, 1f)
                    canvas.drawRect(cell.left, cell.bottom - dp(3f),
                        cell.left + cell.width() * progress, cell.bottom, progressPaint)
                }
            }
            if (visibleCells == 0) {
                val noListings = RectF(leftWidth + dp(2f), top + dp(4f), right - dp(2f), bottom - dp(4f))
                canvas.drawRoundRect(noListings, dp(5f), dp(5f), altCellPaint)
                canvas.drawText("No listings", noListings.left + dp(10f),
                    noListings.centerY() + subtitlePaint.textSize * 0.35f, subtitlePaint)
            }
        }

        val nowX = leftWidth + ((now - timelineStartMs()).toFloat() / HOUR_MS) * pixelsPerHour
        if (nowX in leftWidth..right) {
            // High-contrast current-time marker, confined to the top time ruler.
            canvas.drawLine(nowX, dp(1f), nowX, headerHeight - dp(1f), nowPaint)
            canvas.drawCircle(nowX, dp(3f), dp(4f), nowPaint)
        }
    }

    private fun drawChannelLogo(canvas: Canvas, channel: OtaChannel, top: Float) {
        val numberWidth = width * CHANNEL_NUMBER_FRACTION
        val gap = width * CHANNEL_GAP_FRACTION
        val logoWidth = width * LOGO_BOX_WIDTH_FRACTION
        val logoHeight = width * LOGO_BOX_HEIGHT_FRACTION
        val left = numberWidth + gap
        val rect = RectF(left, top + (rowHeight - logoHeight) / 2f, left + logoWidth,
            top + (rowHeight + logoHeight) / 2f)
        canvas.drawRoundRect(rect, dp(5f), dp(5f), logoBackgroundPaint)
        val bitmap = imageCache.bitmap(channel.logoUrl)
        if (bitmap != null && !bitmap.isRecycled) {
            val maxWidth = width * LOGO_IMAGE_WIDTH_FRACTION
            val maxHeight = width * LOGO_IMAGE_HEIGHT_FRACTION
            val scale = min(maxWidth / bitmap.width, maxHeight / bitmap.height)
            val drawWidth = bitmap.width * scale
            val drawHeight = bitmap.height * scale
            val dst = RectF(rect.centerX() - drawWidth / 2f, rect.centerY() - drawHeight / 2f,
                rect.centerX() + drawWidth / 2f, rect.centerY() + drawHeight / 2f)
            canvas.drawBitmap(bitmap, null, dst, bitmapPaint)
        } else {
            val label = channel.callSign.take(10)
            canvas.drawText(label, rect.centerX(), rect.centerY() + logoFallbackPaint.textSize * 0.34f, logoFallbackPaint)
            if (channel.logoUrl.isNotBlank()) imageCache.request(channel.logoUrl) { postInvalidate() }
        }
    }

    private val logoBackgroundPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xff1f2430.toInt() }
    private val bitmapPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)

    private fun drawTimeScale(canvas: Canvas) {
        canvas.drawRect(0f, 0f, width.toFloat(), headerHeight, headerPaint)
        canvas.drawRect(0f, 0f, leftWidth, headerHeight, channelPaint)
        canvas.drawText("CHANNEL", width * 0.008f, headerHeight * 0.64f, headerTextPaint)
        val firstHalfHour = floor(timelineStartMs().toDouble() / HALF_HOUR_MS).toLong() * HALF_HOUR_MS
        var time = firstHalfHour
        while (time < timelineEndMs()) {
            val x = leftWidth + ((time - timelineStartMs()).toFloat() / HOUR_MS) * pixelsPerHour
            if (x >= leftWidth && x < width) {
                canvas.drawLine(x, 0f, x, height.toFloat(), separatorPaint)
                canvas.drawText(timeFormat.format(Date(time)), x + dp(7f),
                    headerHeight * 0.64f, headerTextPaint)
            }
            time += HALF_HOUR_MS
        }
        val date = SimpleDateFormat("EEE, MMM d", Locale.getDefault()).format(Date(timelineStartMs()))
        canvas.drawText(date, width * 0.008f, headerHeight * 0.88f, timePaint)
    }

    private fun timelineStartMs(): Long =
        floor(selectedTimeMs.toDouble() / HALF_HOUR_MS).toLong() * HALF_HOUR_MS

    private fun timelineEndMs(): Long =
        timelineStartMs() + ((width - leftWidth) / pixelsPerHour * HOUR_MS).toLong()

    private fun airingAt(channelId: String, timeMs: Long): ProgramAiring? =
        airingsByChannel[channelId].orEmpty().firstOrNull { timeMs >= it.startMs && timeMs < it.endMs }

    /**
     * Move focus between adjacent program tiles on the selected channel.
     * Program durations are variable; a two-hour airing is still one step.
     */
    private fun moveProgram(direction: Int, currentHourBoundaryMs: Long? = null) {
        if (direction == 0) return
        val channel = selectedChannel() ?: return
        val rowAirings = airingsByChannel[channel.identifier].orEmpty()
        val currentAiring = airingAt(channel.identifier, selectedTimeMs)
        val target = if (direction > 0) {
            if (currentAiring != null) {
                rowAirings.firstOrNull { it.startMs >= currentAiring.endMs }
            } else {
                rowAirings.firstOrNull { it.startMs > selectedTimeMs }
            }
        } else {
            if (currentAiring != null) {
                rowAirings.lastOrNull { it.endMs <= currentAiring.startMs }
            } else {
                rowAirings.lastOrNull { it.endMs <= selectedTimeMs }
            }
        } ?: return

        var targetTime = target.startMs
        // Do not jump over the current-hour sidebar boundary when the preceding
        // program starts earlier than that boundary.
        if (direction < 0 && currentHourBoundaryMs != null &&
            selectedTimeMs > currentHourBoundaryMs && targetTime < currentHourBoundaryMs
        ) {
            targetTime = currentHourBoundaryMs
        }
        selectedTimeMs = clampToCachedSchedule(targetTime)
        notifySelectedProgram()
        invalidate()
    }

    private fun clampToCachedSchedule(candidate: Long): Long {
        if (scheduleStartMs == Long.MAX_VALUE || scheduleEndMs == Long.MIN_VALUE) {
            return candidate.coerceAtLeast(0L)
        }
        val last = scheduleEndMs.coerceAtLeast(scheduleStartMs + 1L) - 1L
        return candidate.coerceIn(scheduleStartMs, last)
    }

    private fun notifySelectedProgram() {
        val channel = selectedChannel() ?: return
        val airing = airingAt(channel.identifier, selectedTimeMs)
        if (channel.identifier == lastNotifiedChannelId && airing?.path == lastNotifiedProgramPath) return
        lastNotifiedChannelId = channel.identifier
        lastNotifiedProgramPath = airing?.path
        onSelectedProgramChanged?.invoke(channel, airing)
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        when (keyCode) {
            KeyEvent.KEYCODE_DPAD_UP -> { selectChannel(-1); return true }
            KeyEvent.KEYCODE_DPAD_DOWN -> { selectChannel(1); return true }
            KeyEvent.KEYCODE_DPAD_RIGHT -> { moveProgram(1); return true }
            KeyEvent.KEYCODE_DPAD_LEFT -> {
                // The sidebar is anchored to the current clock hour. Until that
                // boundary is reached, LEFT selects the preceding program tile,
                // regardless of the tile's actual duration.
                val currentHourStart = floor(
                    System.currentTimeMillis().toDouble() / HOUR_MS
                ).toLong() * HOUR_MS
                if (timelineStartMs() <= currentHourStart) {
                    onOpenSidebar?.invoke()
                } else {
                    moveProgram(-1, currentHourStart)
                }
                return true
            }
            KeyEvent.KEYCODE_PAGE_DOWN -> { moveTime(1); return true }
            KeyEvent.KEYCODE_PAGE_UP -> { moveTime(-1); return true }
            KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> { moveDay(1); return true }
            KeyEvent.KEYCODE_MEDIA_REWIND -> { moveDay(-1); return true }
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> {
                val channel = selectedChannel()
                val airing = selectedProgram()
                if (channel != null && airing != null && airing.startMs > System.currentTimeMillis()) {
                    onSelectFutureProgram?.invoke(channel, airing)
                } else {
                    channel?.let { onSelectedChannel?.invoke(it) }
                }
                return true
            }
        }
        return super.onKeyDown(keyCode, event)
    }

    private fun visibleRows(): Int = max(1, floor((height - headerHeight) / rowHeight).toInt())

    private fun ellipsize(value: String, maxWidth: Float, paint: Paint): String {
        if (paint.measureText(value) <= maxWidth) return value
        var result = value
        while (result.isNotEmpty() && paint.measureText("$result…") > maxWidth) result = result.dropLast(1)
        return if (result.isEmpty()) "" else "$result…"
    }

    private fun drawCentered(canvas: Canvas, message: String, y: Float) {
        val paint = Paint(headerTextPaint).apply { textAlign = Paint.Align.CENTER }
        canvas.drawText(message, width / 2f, y, paint)
    }

    private fun dp(value: Float): Float = value * resources.displayMetrics.density

    companion object {
        fun prepare(channels: List<OtaChannel>, airings: List<ProgramAiring>): PreparedGuideData {
            val sortedAirings = airings.sortedBy(ProgramAiring::startMs)
            val byChannel = sortedAirings.groupBy(ProgramAiring::channelId)
            val channelIds = channels.mapTo(HashSet(), OtaChannel::identifier)
            val matched = sortedAirings.count { it.channelId in channelIds }
            return PreparedGuideData(
                channels = channels,
                airings = sortedAirings,
                airingsByChannel = byChannel,
                matchedAirings = matched,
                scheduleStartMs = sortedAirings.firstOrNull()?.startMs ?: Long.MAX_VALUE,
                scheduleEndMs = sortedAirings.maxOfOrNull(ProgramAiring::endMs) ?: Long.MIN_VALUE
            )
        }

        fun emptyPrepared(): PreparedGuideData = PreparedGuideData(
            channels = emptyList(),
            airings = emptyList(),
            airingsByChannel = emptyMap(),
            matchedAirings = 0,
            scheduleStartMs = Long.MAX_VALUE,
            scheduleEndMs = Long.MIN_VALUE
        )

        private const val HOUR_MS = 60L * 60L * 1000L
        private const val HALF_HOUR_MS = 30L * 60L * 1000L
        private const val PAGE_HOURS = 6L
        private const val DAY_MS = 24L * HOUR_MS
        private const val ROW_HEIGHT_FRACTION = 0.052f
        private const val CHANNEL_COLUMN_FRACTION = 0.12f
        private const val CHANNEL_NUMBER_FRACTION = 0.042f
        private const val CHANNEL_GAP_FRACTION = 0.003f
        private const val LOGO_BOX_WIDTH_FRACTION = 0.066f
        private const val LOGO_BOX_HEIGHT_FRACTION = 0.037f
        private const val LOGO_IMAGE_WIDTH_FRACTION = 0.056f
        private const val LOGO_IMAGE_HEIGHT_FRACTION = 0.030f
        private const val HEADER_HEIGHT_FRACTION = 0.030f
        private const val PIXELS_PER_HOUR_FRACTION = 0.44f
        private const val TITLE_TEXT_FRACTION = 0.0105f
        private const val SUBTITLE_TEXT_FRACTION = 0.0082f
        private const val TIME_TEXT_FRACTION = 0.008f
        private const val NUMBER_TEXT_FRACTION = 0.013f
        private const val HEADER_TEXT_FRACTION = 0.0105f
        private const val LOGO_TEXT_FRACTION = 0.0085f
    }
}
