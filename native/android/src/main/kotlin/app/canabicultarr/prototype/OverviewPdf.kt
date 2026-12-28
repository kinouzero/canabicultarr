package app.canabicultarr.prototype

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Typeface
import android.graphics.pdf.PdfDocument
import android.text.TextPaint
import android.text.TextUtils
import app.canabicultarr.engine.FileCopy
import app.canabicultarr.engine.OverviewPdf
import app.canabicultarr.engine.OverviewPdfLine
import java.io.ByteArrayOutputStream
import java.text.NumberFormat
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.util.Locale
import kotlin.io.encoding.Base64
import org.json.JSONObject

internal fun OverviewPdf.render(labels: JSONObject, locale: Locale): FileCopy {
    val renderer = OverviewRenderer(labels, locale)
    val output = ByteArrayOutputStream()
    val document = PdfDocument()
    try {
        pages.forEachIndexed { index, lines ->
            val page = document.startPage(PdfDocument.PageInfo.Builder(595, 842, index + 1).create())
            try {
                renderer.draw(page.canvas, this, lines, index + 1)
            } finally {
                document.finishPage(page)
            }
        }
        document.writeTo(output)
    } finally {
        document.close()
    }
    return FileCopy(filename, Base64.encode(output.toByteArray()))
}

private class OverviewRenderer(private val labels: JSONObject, locale: Locale) {
    private val green = Color.rgb(22, 70, 56)
    private val quiet = Color.rgb(74, 99, 89)
    private val tint = Color.rgb(231, 244, 236)
    private val palette = listOf(Color.rgb(30, 104, 158), green, Color.rgb(153, 87, 27))
    private val legend = listOf("activityWaterings", "maintenance", "activityTransitions").map(labels::getString)
    private val paint = TextPaint(Paint.ANTI_ALIAS_FLAG)
    private val numbers = NumberFormat.getNumberInstance(locale)
    private val date = DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM).withLocale(locale)
    private val timestamp = DateTimeFormatter.ofLocalizedDateTime(FormatStyle.MEDIUM, FormatStyle.SHORT)
        .withLocale(locale).withZone(ZoneId.systemDefault())

    fun draw(canvas: Canvas, report: OverviewPdf, lines: List<OverviewPdfLine>, page: Int) = with(canvas) {
        drawColor(Color.WHITE)
        paint.color = green
        drawRoundRect(36f, 27f, 559f, 31f, 2f, 2f, paint)
        text("Canabicultarr", 36f, 57f, 230f, 19f, bold = true)
        text(labels.getString(report.title), 559f, 57f, 274f, 14f, bold = true, right = true)
        text(report.site, 36f, 82f, 318f, 13f, bold = true)
        text(timestamp.format(Instant.ofEpochMilli(report.createdAt)), 559f, 82f, 195f, 10f, quiet, right = true)
        lines.forEachIndexed { index, line -> row(line, 106f + index * 28f) }
        paint.color = tint
        drawRect(36f, 781f, 559f, 782f, paint)
        text("Canabicultarr", 36f, 802f, 255f, 10f, quiet, bold = true)
        text("$page / ${report.pages.size}", 559f, 802f, 240f, 10f, quiet, right = true)
    }

    private fun Canvas.row(line: OverviewPdfLine, top: Float) {
        val baseline = top + 18f
        if (line.kind == "legend") {
            legend.forEachIndexed { i, label ->
                val left = 50f + i * 172f
                paint.color = palette[i]
                drawCircle(left, top + 14f, 4f, paint)
                text(label, left + 10f, baseline, 151f, 10f, quiet)
            }
            return
        }
        val heading = line.kind == "heading"
        val day = line.kind == "day"
        val translated = labels.optString(line.label, line.label)
        val label = when {
            heading -> listOf(translated, line.name).filter(String::isNotBlank).joinToString(" · ")
            line.kind == "reading" -> listOf(line.name, translated).filter(String::isNotBlank).joinToString(" · ")
            translated.isNotEmpty() -> translated
            day -> date.format(LocalDate.parse(line.name))
            else -> line.name
        }
        if (line.kind == "trend") {
            text(label, 46f, baseline, 142f, 11f)
            trend(top, line.bars)
            return
        }
        val value = line.value.toBigDecimalOrNull()?.let {
            numbers.maximumFractionDigits = it.scale().coerceAtLeast(0)
            numbers.minimumFractionDigits = numbers.maximumFractionDigits
            numbers.format(it)
        } ?: line.value
        if (heading) {
            paint.color = tint
            drawRoundRect(36f, top + 1f, 559f, top + 27f, 5f, 5f, paint)
        } else {
            paint.color = tint
            drawRect(46f, top + 27f, 549f, top + 27.5f, paint)
        }
        val chart = day || line.kind == "bar"
        if (chart) {
            paint.color = tint
            drawRect(257f, top + 11f, 442f, top + 18f, paint)
            var x = 257f
            line.bars.forEachIndexed { i, amount ->
                paint.color = if (day) palette[i] else green
                val end = x + 185f * amount / 1000f
                drawRect(x, top + 11f, end, top + 18f, paint)
                x = end
            }
        }
        val width = if (chart) 200f else if (value.isEmpty()) 503f else 339f
        text(label, 46f, baseline, width, if (heading) 12f else 11f, bold = heading)
        text(value, 549f, baseline, if (chart) 99f else 154f, 11f, bold = true, right = true)
    }

    private fun Canvas.trend(top: Float, points: List<Int>) {
        if (points.isEmpty()) return
        val left = 199f
        val width = 350f
        val bottom = top + 24.5f
        paint.color = tint
        drawRect(left, bottom - 21f, left + width, bottom, paint)
        paint.color = green
        fun y(value: Int) = bottom - value * 21f / 1000f
        if (points.size == 1) {
            drawCircle(left + width / 2f, y(points.first()), 2f, paint)
            return
        }
        val curve = Path()
        curve.moveTo(left, y(points.first()))
        for (i in 1..points.lastIndex) curve.lineTo(left + width * i / points.lastIndex, y(points[i]))
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 1.6f
        paint.strokeJoin = Paint.Join.ROUND
        drawPath(curve, paint)
        paint.style = Paint.Style.FILL
    }

    private fun Canvas.text(
        value: String, x: Float, y: Float, width: Float, size: Float, color: Int = green,
        bold: Boolean = false, right: Boolean = false,
    ) {
        paint.textSize = size
        paint.typeface = if (bold) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
        paint.color = color
        paint.textAlign = if (right) Paint.Align.RIGHT else Paint.Align.LEFT
        val line = value.replace('\n', ' ').replace('\r', ' ')
        drawText(TextUtils.ellipsize(line, paint, width, TextUtils.TruncateAt.END).toString(), x, y, paint)
    }
}
