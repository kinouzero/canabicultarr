package app.canabicultarr.engine

import kotlin.io.encoding.Base64

// A small compressed file can still ask a platform decoder for a very large bitmap.
// Accept only the bounded baseline JPEGs produced for workspace rows.
internal fun String.isSmallJpeg(): Boolean {
    if (length !in 1..32768) return false
    val bytes = try {
        Base64.decode(this)
    } catch (_: IllegalArgumentException) {
        return false
    }
    fun byte(index: Int) = bytes[index].toInt() and 0xff
    fun word(index: Int) = (byte(index) shl 8) or byte(index + 1)
    if (bytes.size < 16 || word(0) != 0xffd8 || word(bytes.size - 2) != 0xffd9) return false
    var offset = 2
    while (offset <= bytes.size - 4) {
        val marker = word(offset)
        val size = word(offset + 2)
        offset += 2
        if (size < 2 || offset + size > bytes.size) return false
        when (marker) {
            0xffc0 -> return size >= 8 && word(offset + 3) in 1..160 && word(offset + 5) in 1..160
            in 0xffe0..0xffef, 0xfffe, 0xffdb, 0xffc4, 0xffdd -> offset += size
            else -> return false
        }
    }
    return false
}
