package com.aman.lumora

import java.text.ParseException
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

/** Works out when a photo or video was taken, in seconds, from what's at hand. Null when unknown. */
object DateGuess {
    /** A date read from a file name; [hasTime] is false when the name only holds the day. */
    data class FromName(val seconds: Long, val hasTime: Boolean)

    /** The date an item shows and sorts by; [dayOnly] when its time of day isn't known. */
    data class Dated(val seconds: Long, val dayOnly: Boolean = false)

    private const val DAY = 86_400L
    private const val OLDEST_EPOCH_NAME = 1_262_304_000L // 2010; earlier 13-digit names are just numbers.

    // IMG_20231201_123456, VID_..., PXL_20231201_123456789, Screenshot_20231201-123456
    private val compact = Regex("""(?<!\d)((?:19|20)\d{2})(\d{2})(\d{2})[_\-\s.]?(\d{2})(\d{2})(\d{2})\d{0,3}(?!\d)""")

    // "WhatsApp Image 2023-12-01 at 1.34.56 PM", "Screenshot 2023-12-01 at 13.34.56"
    private val spoken = Regex(
        """(?<!\d)((?:19|20)\d{2})-(\d{2})-(\d{2}) at (\d{1,2})[.:\-](\d{2})[.:\-](\d{2})(?:[\s\u202F]?([AaPp])\.?[Mm](?![A-Za-z]))?""")

    // Screenshot_2023-12-01-12-34-56-123_app, photo_2023-12-01_12-34-56, signal-2023-12-01-123456
    private val dashed = Regex("""(?<!\d)((?:19|20)\d{2})-(\d{2})-(\d{2})[_\-\sT](\d{2})[\-.:]?(\d{2})[\-.:]?(\d{2})""")

    // IMG-20231201-WA0001: the day and that day's running number, no time.
    private val whatsApp = Regex("""(?<![A-Za-z])(?:IMG|VID)-((?:19|20)\d{6})-WA(\d{1,9})""")

    // FB_IMG_1701434096000, mmexport1701434096000, 1701434096000: milliseconds when it was saved.
    private val epochMillis = Regex("""^(?:FB_IMG_|FB_VID_|mmexport)?(\d{13})(?:[ _\-(~][^.]*)?\.[A-Za-z0-9]+$""")

    /** The date in a camera, screenshot or messaging app file name, in local time. */
    fun readName(name: String, zone: TimeZone = TimeZone.getDefault()): FromName? {
        val found = fromParts(name, zone) ?: return null
        // A name can't hold a day that hasn't happened yet.
        return found.takeIf { it.seconds <= System.currentTimeMillis() / 1000 + DAY }
    }

    fun fromName(name: String, zone: TimeZone = TimeZone.getDefault()): Long? = readName(name, zone)?.seconds

    private fun fromParts(name: String, zone: TimeZone): FromName? {
        fun timed(seconds: Long?) = seconds?.let { FromName(it, true) }
        compact.find(name)?.let { match ->
            val (y, mo, d, h, mi, se) = match.destructured
            return timed(parse("$y$mo$d$h$mi$se", "yyyyMMddHHmmss", zone))
        }
        spoken.find(name)?.let { match ->
            val (y, mo, d, h, mi, se, half) = match.destructured
            var hour = h.toInt()
            if (half.isNotEmpty()) {
                if (hour !in 1..12) return null
                hour = hour % 12 + if (half.equals("p", ignoreCase = true)) 12 else 0
            }
            return timed(parse("$y$mo$d${hour.toString().padStart(2, '0')}$mi$se", "yyyyMMddHHmmss", zone))
        }
        dashed.find(name)?.let { match ->
            val (y, mo, d, h, mi, se) = match.destructured
            return timed(parse("$y$mo$d$h$mi$se", "yyyyMMddHHmmss", zone))
        }
        whatsApp.find(name)?.let { match ->
            val (day, number) = match.destructured
            val noon = parse("${day}120000", "yyyyMMddHHmmss", zone) ?: return null
            // Noon keeps the day right in any time zone; the running number keeps the day's order.
            return FromName(noon + minOf(number.toLong(), DAY / 2 - 1), false)
        }
        epochMillis.find(name)?.let { match ->
            val seconds = match.groupValues[1].toLong() / 1000
            return timed(seconds.takeIf { it > OLDEST_EPOCH_NAME })
        }
        return null
    }

    /**
     * The date for a file on the phone. Its own capture date wins. Without one, the name's date is used
     * in place of [addedSeconds] (when the file reached the phone), which for copied or restored files
     * is just the day of the copy.
     */
    fun resolve(takenSeconds: Long, name: String, addedSeconds: Long, zone: TimeZone = TimeZone.getDefault()): Dated {
        if (takenSeconds > 0) return Dated(takenSeconds)
        val named = readName(name, zone) ?: return Dated(addedSeconds)
        if (addedSeconds > 0) {
            // Nothing is taken after it reaches the phone, so such a name means something else.
            if (named.seconds > addedSeconds + DAY) return Dated(addedSeconds)
            // The name only has the day: if it arrived that same day, the arrival time is closer.
            val zoneId = zone.toZoneId()
            if (!named.hasTime && DayGroups.epochDay(addedSeconds, zoneId) == DayGroups.epochDay(named.seconds, zoneId)) {
                return Dated(addedSeconds)
            }
        }
        return Dated(named.seconds, dayOnly = !named.hasTime)
    }

    /** Whether a saved date is well after the one in the name, so it is likely the day of a copy. */
    fun looksLikeCopyDate(savedSeconds: Long, name: String, zone: TimeZone = TimeZone.getDefault()): Boolean {
        val named = fromName(name, zone) ?: return false
        return savedSeconds - named > DAY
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
