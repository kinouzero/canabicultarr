package app.canabicultarr.prototype

import android.content.Context
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import app.canabicultarr.engine.AndroidSites
import app.canabicultarr.engine.ExportedDocument
import app.canabicultarr.engine.RecordRequest
import java.io.File
import java.time.ZonedDateTime
import java.util.Locale
import kotlin.io.encoding.Base64
import org.json.JSONObject

internal fun checkOverviewPdf(context: Context, local: AndroidSites, site: String) {
    val overview = RecordRequest.Workspace("overview", site).withActivityWindow(ZonedDateTime.now(), 30)
    val csv = (local.execute(overview.reportExport("csv")).data.single() as ExportedDocument).file
    check(csv.name.endsWith(".csv"))
    check(Base64.decode(csv.content).decodeToString().lines().count { "\"activityReport\"" in it } == 90)
    val report = checkNotNull(local.execute(overview.reportExport()).overviewPdf)
    val labels = JSONObject(context.assets.open("fr.json").bufferedReader().use { it.readText() })
    val copy = report.render(labels, Locale.FRANCE)
    val file = File.createTempFile("overview", ".pdf", context.cacheDir)
    try {
        file.writeBytes(Base64.decode(copy.content))
        PdfRenderer(ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)).use { pdf ->
            check(pdf.pageCount == report.pages.size && pdf.pageCount > 1)
            for (i in 0 until pdf.pageCount) pdf.openPage(i).use { check(it.width == 595 && it.height == 842) }
        }
    } finally {
        file.delete()
    }
}
