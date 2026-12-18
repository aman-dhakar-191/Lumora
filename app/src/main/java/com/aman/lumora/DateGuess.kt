package com.aman.lumora

import java.text.ParseException
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

/** Works out when a photo or video was taken, in seconds, from what's at hand. Null when unknown. */
object DateGuess {
    private val nameDate = Regex("""(?<!\d)((?:19|20)\d{2})(\d{2})(\d{2})[_\-\s.]?(\d{2})(\d{2})(\d{2})\d{0,3}(?!\d)""")

    /** From names like IMG_20231201_123456.jpg, VID_20231201_123456.mp4 or PXL_20231201_123456789.jpg, in local time. */
    fun fromName(name: String, zone: TimeZone = TimeZone.getDefault()): Long? {
        val match = nameDate.find(name) ?: return null
        val (y, mo, d, h, mi, se) = match.destructured
        return parse("$y$mo$d$h$mi$se", "yyyyMMddHHmmss", zone)
    }

    /** From EXIF's "2023:12:01 12:34:56", which is local time. */
    fun fromExif(value: String?, zone: TimeZone = TimeZone.getDefault()): Long? {
        val text = value?.trim()?.takeIf { it.length >= 19 } ?: return null
        return parse(text.substring(0, 19), "yyyy:MM:dd HH:mm:ss", zone)
    }

    /** From a video's own date, "20231201T123456.000Z", which is UTC. */
    fun fromVideo(value: String?): Long? {
        val text = value?.trim()?.takeIf { it.length >= 15 } ?: return null
        return parse(text.substring(0, 15), "yyyyMMdd'T'HHmmss", TimeZone.getTimeZone("UTC"))
    }

    private fun parse(text: String, pattern: String, zone: TimeZone): Long? = try {
        val format = SimpleDateFormat(pattern, Locale.US).apply { isLenient = false; timeZone = zone }
        val millis = format.parse(text)?.time ?: return null
        // A camera with no clock set writes 1970 or similar; ignore anything before 1990.
        (millis / 1000).takeIf { it > 631152000L }
    } catch (_: ParseException) {
        null
    }
}
