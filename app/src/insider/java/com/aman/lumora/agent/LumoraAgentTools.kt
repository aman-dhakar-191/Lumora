package com.aman.lumora.agent

import com.aman.lumora.Places
import android.Manifest
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import com.aman.lumora.LibraryStore
import com.aman.lumora.memorybook.MemoryBook
import com.aman.lumora.memorybook.MemoryBookUploads
import io.github.amandhakar.agenttools.AgentTool
import io.github.amandhakar.agenttools.AgentToolService
import io.github.amandhakar.agenttools.AgentTools
import io.github.amandhakar.agenttools.ToolResult
import io.github.amandhakar.agenttools.schema
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * Lumora's tools for AI agents (Agent Tools SDK). Off until the user turns on Settings > AI agents, and each agent
 * app must be allowed once from a notification. Agents only ever see what [AgentMedia.all] lists: never Private
 * Space, Hidden Space or hidden albums, not even their names or counts.
 */
class LumoraAgentTools : AgentToolService() {

    override fun isEnabled(): Boolean = AgentPrefs(this).enabled

    override fun eventsEnabled(): Boolean = AgentPrefs(this).let { it.enabled && it.events }

    override fun instructions(): String =
        "Lumora is the user's photo gallery. Ids look like ms:123 (photo) or ms:video:123 (video). Start with " +
            "find_photos or list_albums, then preview_photos to look at a few. If you need a photo at full size (to edit it or read " +
            "fine detail with tools of your own), photo_file sends the original file. For what happens in a video, use " +
            "video_frames (frames with their times on one picture) and video_transcript (the words spoken). If you can open " +
            "files (for example with ffmpeg or Whisper in a sandbox), video_clip sends the video file itself and video_audio " +
            "just its sound, up to 10 MB each. Private and hidden albums are never " +
            "visible here, so never guess about them. Searching by place or by words in photos only covers photos Lumora " +
            "has already checked; results say how many, and index_photos checks more. photo_location gives a \"lat,lng\" " +
            "that Pinpoint's start_navigation takes as place_id. share_to_whatsapp takes a number from Contacts' " +
            "search_contacts. Ask the user in chat before move_to_trash, set_wallpaper, share_to_whatsapp or " +
            "share_to_memorybook (name the MemoryBook album). share_to_memorybook also asks on the phone and waits up to " +
            "2 minutes for the answer; its reason heads that question, so fill it in. The phone doesn't ask again for " +
            "move_to_trash or set_wallpaper, except that Android may ask to confirm Trash."

    override fun tools(): List<AgentTool> = listOf(
        findPhotos, listAlbums, photoDetails, previewPhotos, photoFile, videoFrames, videoClip, videoAudio, videoTranscript, onThisDay, photoLocation, findClutter, listTrash,
        indexPhotos, createAlbum, addToAlbum, removeFromAlbum, moveToTrash, restoreFromTrash, setFavourite,
        setWallpaper, shareToWhatsApp, listMemoryBookAlbums, shareToMemoryBook,
    )

    // ------------------------------------------------------------------------------------------ Helpers

    private val zone: ZoneId get() = ZoneId.systemDefault()
    private val timeFormat = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")

    private fun localTime(seconds: Long): String =
        if (seconds <= 0) "" else Instant.ofEpochSecond(seconds).atZone(zone).format(timeFormat)

    private fun itemJson(item: AgentItem, extra: JSONObject.() -> Unit = {}): JSONObject = JSONObject()
        .put("id", item.id)
        .put("name", item.name)
        .put("taken", localTime(item.dateSeconds))
        .apply {
            // Only worth saying when it reached the phone on another day than it was taken.
            val added = localTime(item.addedSeconds)
            if (added.isNotEmpty() && added.take(10) != localTime(item.dateSeconds).take(10)) put("added", added)
        }
        .put("kind", if (item.isVideo) "video" else if (item.isScreenshot) "screenshot" else "photo")
        .put("album", item.albumName)
        .put("sizeMB", Math.round(item.sizeBytes / 104857.6) / 10.0)
        .apply {
            if (item.width > 0) put("width", item.width).put("height", item.height)
            if (item.isVideo && item.durationMs > 0) put("seconds", item.durationMs / 1000)
            if (item.isFavorite) put("favourite", true)
            extra()
        }

    private fun parseDate(s: String, field: String): LocalDate? {
        val t = s.trim()
        if (t.isEmpty()) return null
        return try {
            LocalDate.parse(t)
        } catch (_: Exception) {
            throw IllegalArgumentException("$field must look like 2026-12-17")
        }
    }

    private fun ids(args: JSONObject, max: Int): List<String> {
        val arr = args.optJSONArray("ids") ?: throw IllegalArgumentException("ids is missing")
        val out = (0 until arr.length()).map { arr.optString(it).trim() }.filter { it.isNotEmpty() }.distinct()
        require(out.isNotEmpty()) { "ids is empty" }
        require(out.size <= max) { "At most $max ids at once" }
        return out
    }

    /** The items for [ids] among what agents may see. Unknown, hidden or private ids are reported as not found. */
    private fun resolve(ids: List<String>): Pair<List<AgentItem>, List<String>> = AgentMedia.byIds(this, ids)

    private fun outcome(o: AgentActions.Outcome, extra: JSONObject.() -> Unit = {}): ToolResult = when (o) {
        is AgentActions.Outcome.Done -> ToolResult.json(JSONObject().put("done", o.count).put("note", o.note).apply(extra))
        is AgentActions.Outcome.AskedOnPhone -> ToolResult.json(JSONObject().put("waitingOnPhone", true).put("note", o.note).apply(extra))
        is AgentActions.Outcome.Failed -> ToolResult.error(o.message)
    }

    private fun canReadLocation(): Boolean = Build.VERSION.SDK_INT < 29 ||
        checkSelfPermission(Manifest.permission.ACCESS_MEDIA_LOCATION) == PackageManager.PERMISSION_GRANTED

    private fun needMedia() {
        val p = if (Build.VERSION.SDK_INT >= 33) Manifest.permission.READ_MEDIA_IMAGES else Manifest.permission.READ_EXTERNAL_STORAGE
        if (checkSelfPermission(p) != PackageManager.PERMISSION_GRANTED) {
            throw SecurityException("Lumora can't read photos. Open Lumora once and allow photo access.")
        }
    }

    private fun saveLibrary(change: (com.aman.lumora.Library) -> com.aman.lumora.Library): com.aman.lumora.Library {
        val store = LibraryStore(this)
        synchronized(LibraryChanges) {
            val next = change(store.load())
            store.save(next)
            LibraryChanges.changed()
            return next
        }
    }

    // Read tools wait at most 20 s at the bridge, so slow work gets a smaller budget.
    private val readBudgetMs = 11_000L

    // ------------------------------------------------------------------------------------------ Find

    private val findPhotos = AgentTool(
        name = "find_photos",
        title = "Find photos",
        description = "Finds photos and videos, newest first, by date range, album, kind, favourites, place (where they " +
            "were taken) and words in the photo (like a Wi-Fi password or a receipt). Returns total matches, counts by " +
            "month, and up to `limit` items with id, name, time taken, album and size. Place and text search only " +
            "cover photos Lumora has checked so far; the result says how many. from and to use the day it was taken; " +
            "for something downloaded or received on a day use by=added. Hidden and private albums are never " +
            "included, so totals can be lower than the app shows.",
        inputSchema = schema {
            string("from", "First day, like 2026-11-01 (local time)")
            string("to", "Last day, like 2026-11-30 (local time)")
            string("by", "Which date from and to mean: taken (default, when it was shot or recorded) or added " +
                "(when it reached the phone; use it for things downloaded, received or copied on a day)")
            string("album", "Album name (phone album like Camera or WhatsApp Images, or a Lumora album), or an album id from list_albums")
            string("kind", "photos, videos, screenshots or all (default all)")
            boolean("favourites", "Only favourites")
            string("place", "A place name, like Goa or Hyderabad; matches photos taken within its area")
            string("near", "\"lat,lng\" to match photos taken near a point (use with radius_km)")
            integer("radius_km", "Distance for place or near (default from the place, or 5 km)", min = 1, max = 2000)
            string("text", "Words that appear in the photo, like \"wifi password\" or \"invoice\"")
            integer("limit", "Most items to return (default 20)", min = 1, max = 100)
            integer("offset", "Skip this many matches, for the next page", min = 0)
        },
    ) { args ->
        needMedia()
        val prefs = AgentPrefs(this)
        val library = AgentMedia.library(this)
        var items = AgentMedia.all(this, library)
        val from = parseDate(args.optString("from"), "from")
        val to = parseDate(args.optString("to"), "to")
        val byAdded = when (args.optString("by").trim().lowercase().ifEmpty { "taken" }) {
            "taken" -> false
            "added" -> true
            else -> throw IllegalArgumentException("by must be taken or added")
        }
        when (args.optString("kind").trim().lowercase().ifEmpty { "all" }) {
            "photos", "photo" -> items = items.filter { !it.isVideo && !it.isScreenshot }
            "videos", "video" -> items = items.filter { it.isVideo }
            "screenshots", "screenshot" -> items = items.filter { it.isScreenshot }
            "all" -> Unit
            else -> throw IllegalArgumentException("kind must be photos, videos, screenshots or all")
        }
        if (args.optBoolean("favourites", false)) items = items.filter { it.isFavorite }
        val albumArg = args.optString("album").trim()
        if (albumArg.isNotEmpty()) {
            val lumoraAlbum = library.albums.firstOrNull { it.key == albumArg || it.name.equals(albumArg, ignoreCase = true) }
            // A Lumora album and a phone folder can share a name (a "Reelix" album beside the Reelix app's folder),
            // so take both: otherwise an empty or stale Lumora album hides the folder's videos.
            val keys = lumoraAlbum?.items?.toSet().orEmpty()
            val byKey = items.filter { it.albumKey == albumArg }
            val inFolder = byKey.ifEmpty { items.filter { it.albumName.equals(albumArg, ignoreCase = true) } }
            val folderIds = inFolder.mapTo(HashSet()) { it.id }
            items = items.filter { it.id in keys || it.id in folderIds }
        }
        val notes = JSONArray()
        var checked: JSONObject? = null

        val range = inDateRange(items, { it.dateSeconds }, { it.addedSeconds },
            from?.atStartOfDay(zone)?.toEpochSecond(), to?.plusDays(1)?.atStartOfDay(zone)?.toEpochSecond(), byAdded)
        items = range.items
        if (range.arrivedOnly > 0) {
            notes.put("${range.arrivedOnly} more reached the phone in these days (downloaded, received or copied) " +
                "but were taken on other days. Search again with by=added to see them.")
        }
        fun dateOf(item: AgentItem) = if (byAdded && item.addedSeconds > 0) item.addedSeconds else item.dateSeconds

        val placeArg = args.optString("place").trim()
        val nearArg = args.optString("near").trim()
        if (placeArg.isNotEmpty() || nearArg.isNotEmpty()) {
            if (!prefs.places) return@AgentTool ToolResult.error("Searching by place is off in Lumora's Settings > AI agents.")
            if (!canReadLocation()) return@AgentTool ToolResult.error("Lumora doesn't have Android's photo location permission. Turn on \"Where photos were taken\" in Lumora's Settings > AI agents.")
            val center: Places.Place = if (nearArg.isNotEmpty()) {
                val parts = nearArg.split(',').map { it.trim().toDoubleOrNull() }
                require(parts.size == 2 && parts[0] != null && parts[1] != null) { "near must look like 15.49,73.82" }
                Places.Place(nearArg, parts[0]!!, parts[1]!!, 5.0)
            } else {
                Places.find(this, placeArg, 1).firstOrNull()
                    ?: return@AgentTool ToolResult.error("Couldn't find a place called \"$placeArg\" (the phone's place lookup may need internet).")
            }
            val radius = if (args.has("radius_km")) args.optInt("radius_km").toDouble() else center.radiusKm
            val photos = items.filter { !it.isVideo }
            val progress = MediaIndex.ensureLocations(this, photos, readBudgetMs)
            items = photos.filter { p ->
                val loc = MediaIndex.location(this, p) ?: return@filter false
                Places.distanceKm(center.lat, center.lng, loc.first, loc.second) <= radius
            }
            checked = JSONObject().put("place", center.label).put("radiusKm", radius)
                .put("photosCheckedForPlace", progress.done).put("photosInRange", progress.total)
            if (progress.done < progress.total) notes.put("Only ${progress.done} of ${progress.total} photos have been checked for where they were taken. Call index_photos with what=places to check more, then search again.")
        }

        val textArg = args.optString("text").trim()
        var snippets: Map<String, String> = emptyMap()
        if (textArg.isNotEmpty()) {
            if (!prefs.readText) return@AgentTool ToolResult.error("Searching words in photos is off in Lumora's Settings > AI agents.")
            val photos = items.filter { !it.isVideo }
            val budget = if (checked != null) readBudgetMs / 3 else readBudgetMs
            val progress = MediaIndex.ensureText(this, photos, budget)
            val hits = MediaIndex.searchText(this, photos, textArg)
            snippets = hits.associate { it.first.id to it.second }
            items = hits.map { it.first }
            (checked ?: JSONObject().also { checked = it })
                .put("photosReadForText", progress.done).put("photosToRead", progress.total)
            if (progress.done < progress.total) notes.put("Lumora has read the words in ${progress.done} of ${progress.total} photos so far. Call index_photos with what=text to read more, then search again.")
        }

        val limit = args.optInt("limit", 20).coerceIn(1, 100)
        val offset = args.optInt("offset", 0).coerceAtLeast(0)
        val months = items.groupingBy {
            val seconds = dateOf(it)
            if (seconds <= 0) "unknown" else Instant.ofEpochSecond(seconds).atZone(zone).let { d -> "%04d-%02d".format(d.year, d.monthValue) }
        }.eachCount()
        val out = JSONArray()
        items.drop(offset).take(limit).forEach { item ->
            out.put(itemJson(item) { snippets[item.id]?.let { put("textMatch", it) } })
        }
        ToolResult.json(JSONObject()
            .put("total", items.size)
            .put("returned", out.length())
            .put("offset", offset)
            .put("byMonth", JSONObject(months.toSortedMap(compareByDescending { it }) as Map<*, *>))
            .apply {
                if (items.isNotEmpty()) put("newest", localTime(dateOf(items.first()))).put("oldest", localTime(dateOf(items.last())))
                checked?.let { put("search", it) }
                if (notes.length() > 0) put("notes", notes)
            }
            .put("items", out))
    }

    private val listAlbums = AgentTool(
        name = "list_albums",
        title = "List albums",
        description = "Lists the phone's albums (folders like Camera or WhatsApp Images) and Lumora's own albums, with " +
            "id, name, photo and video counts and the newest item's date. Hidden and private albums are never listed.",
        inputSchema = schema {
            integer("limit", "Most albums to return (default 50)", min = 1, max = 200)
        },
    ) { args ->
        needMedia()
        val library = AgentMedia.library(this)
        val items = AgentMedia.all(this, library)
        val limit = args.optInt("limit", 50).coerceIn(1, 200)
        val phone = JSONArray()
        items.groupBy { it.albumKey }.values
            .sortedByDescending { list -> list.maxOf { it.dateSeconds } }
            .take(limit)
            .forEach { list ->
                val first = list.first()
                phone.put(JSONObject()
                    .put("id", first.albumKey)
                    .put("name", first.albumName)
                    .put("folder", first.relativePath)
                    .put("photos", list.count { !it.isVideo })
                    .put("videos", list.count { it.isVideo })
                    .put("newest", localTime(list.maxOf { it.dateSeconds })))
            }
        val visible = items.associateBy { it.id }
        val lumora = JSONArray()
        library.albums.forEach { a ->
            val inside = a.items.mapNotNull { visible[it] }
            lumora.put(JSONObject()
                .put("id", a.key)
                .put("name", a.name)
                .put("photos", inside.count { !it.isVideo })
                .put("videos", inside.count { it.isVideo })
                .put("newest", localTime(inside.maxOfOrNull { it.dateSeconds } ?: 0)))
        }
        ToolResult.json(JSONObject().put("phoneAlbums", phone).put("lumoraAlbums", lumora))
    }

    private val photoDetails = AgentTool(
        name = "photo_details",
        title = "Photo details",
        description = "Details of up to 20 photos or videos by id: time taken, album, folder, size, and, when Lumora " +
            "has checked them and the switches are on, where they were taken and the words in them.",
        inputSchema = schema {
            string("ids_csv", "Ids from find_photos, separated by commas", required = true)
        },
    ) { args ->
        needMedia()
        val wanted = args.optString("ids_csv").split(',').map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        require(wanted.isNotEmpty()) { "ids_csv is empty" }
        require(wanted.size <= 20) { "At most 20 ids at once" }
        val prefs = AgentPrefs(this)
        val (found, missing) = resolve(wanted)
        val out = JSONArray()
        found.forEach { item ->
            val loc = if (prefs.places && !item.isVideo) MediaIndex.location(this, item) else null
            val place = loc?.let { Places.describe(this, it.first, it.second) }
            val text = if (prefs.readText && !item.isVideo) MediaIndex.text(this, item) else null
            out.put(itemJson(item) {
                put("folder", item.relativePath)
                if (loc != null) put("location", "%.5f,%.5f".format(loc.first, loc.second))
                if (place != null) put("place", place)
                if (!text.isNullOrBlank()) put("text", text.take(600))
            })
        }
        ToolResult.json(JSONObject().put("items", out).apply { if (missing.isNotEmpty()) put("notFound", JSONArray(missing)) })
    }

    private val previewPhotos = AgentTool(
        name = "preview_photos",
        title = "Preview photos",
        description = "Shows you small pictures of up to 4 photos or videos (one frame for a video), so you can describe " +
            "them or help the user pick. Use small (384 px) unless detail matters. For the full-size original, use photo_file. " +
            "For what happens in a video, use video_frames.",
        inputSchema = schema {
            string("ids_csv", "Ids from find_photos, separated by commas (at most 4)", required = true)
            string("size", "small (384 px, default) or medium (768 px)")
        },
    ) { args ->
        needMedia()
        val wanted = args.optString("ids_csv").split(',').map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        require(wanted.isNotEmpty()) { "ids_csv is empty" }
        require(wanted.size <= 4) { "At most 4 previews at once" }
        val side = if (args.optString("size").trim().lowercase() == "medium") 768 else 384
        val (found, missing) = resolve(wanted)
        val images = ArrayList<ToolResult.Image>()
        val shown = JSONArray()
        val failed = JSONArray()
        found.forEach { item ->
            val bytes = AgentMedia.preview(this, item, side, if (side > 400) 70 else 75)
            if (bytes == null) failed.put(item.id) else {
                images += ToolResult.Image(bytes, "image/jpeg")
                shown.put(itemJson(item))
            }
        }
        if (images.isEmpty()) return@AgentTool ToolResult.error("Lumora couldn't make a preview of those items.")
        ToolResult.withImages(JSONObject().put("shown", shown).apply {
            if (missing.isNotEmpty()) put("notFound", JSONArray(missing))
            if (failed.length() > 0) put("noPreview", failed)
        }, images)
    }

    private val photoFile = AgentTool(
        name = "photo_file",
        title = "Get a photo file",
        description = "Sends one photo's own file at full size as an embedded resource, without its location data. Use " +
            "it only when you need the original, for example to edit it or make a video with tools of your own (Pillow, " +
            "ffmpeg) or to read fine detail; to look at photos, preview_photos is far smaller. Through Agent Bridge 0.14.0 " +
            "or later it can be up to 10 MB; older agent apps get a smaller copy. \"original\": true means the picture is " +
            "the phone's file untouched; false means Lumora saved it again as a JPEG (a HEIC with a location, or a file too " +
            "big to send), and width and height give its size.",
        inputSchema = schema {
            string("id", "A photo id from find_photos (like ms:123)", required = true)
        },
    ) { args ->
        needMedia()
        val id = args.optString("id").trim()
        require(id.isNotEmpty()) { "id is missing" }
        val item = resolve(listOf(id)).first.firstOrNull() ?: throw IllegalArgumentException(
            "No photo with id $id now. Android gives a file a new id when an app moves or saves it again, and deleted " +
                "files are gone, so search again with find_photos and use the id it gives.",
        )
        require(!item.isVideo) { "$id is a video. Use video_clip for the video file." }
        val limit = AgentTools.resultLimitBytes() - 20_000
        val f = AgentMedia.photoFile(this, item, limit)
        val ext = when (f.mimeType.lowercase()) {
            "image/png" -> "png"; "image/webp" -> "webp"; "image/heic", "image/heif" -> "heic"; "image/gif" -> "gif"; else -> "jpg"
        }
        ToolResult.withFiles(JSONObject()
            .put("photo", itemJson(item))
            .put("bytes", f.bytes.size)
            .put("mimeType", f.mimeType)
            .put("width", f.width)
            .put("height", f.height)
            .put("original", f.original)
            .put("locationRemoved", f.locationRemoved)
            .apply { f.note?.let { put("note", it) } },
            listOf(ToolResult.File(f.bytes, f.mimeType, "lumora://photo/${item.id}/original.$ext")),
            maxBytes = AgentTools.resultLimitBytes())
    }

    /** One video agents may see, by id. */
    private fun video(args: JSONObject): AgentItem {
        val id = args.optString("id").trim()
        require(id.isNotEmpty()) { "id is missing" }
        val (found, _) = resolve(listOf(id))
        val item = found.firstOrNull() ?: throw IllegalArgumentException(
            "No video with id $id now. Android gives a file a new id when an app moves or saves it again, and deleted " +
                "files are gone, so search again with find_photos and use the id it gives.",
        )
        require(item.isVideo) { "$id is a photo, not a video. Use preview_photos for photos." }
        return item
    }

    private fun seconds(args: JSONObject, key: String): Long? =
        if (!args.has(key) || args.isNull(key)) null else (args.optDouble(key, -1.0).takeIf { it >= 0 }
            ?: throw IllegalArgumentException("$key must be 0 or more"))?.let { (it * 1000).toLong() }

    private val videoFrames = AgentTool(
        name = "video_frames",
        title = "See frames of a video",
        description = "Shows you what happens in a video: 4 to 8 frames spread evenly across it (or across a part you " +
            "choose), on one picture, each labelled with its number and time. Ask again with from_seconds and to_seconds " +
            "to look closer at one part. Sound isn't included; video_transcript gives the words spoken.",
        inputSchema = schema {
            string("id", "A video id from find_photos (like ms:video:123)", required = true)
            integer("count", "How many frames, 4 to 8 (default 6)", min = 4, max = 8)
            integer("from_seconds", "Start of the part to look at (default the start)", min = 0)
            integer("to_seconds", "End of the part to look at (default the end)", min = 1)
            string("size", "small (frames up to 320 px, default) or medium (up to 480 px)")
        },
    ) { args ->
        needMedia()
        val item = video(args)
        val count = args.optInt("count", 6).coerceIn(4, 8)
        val medium = args.optString("size").trim().lowercase() == "medium"
        val from = seconds(args, "from_seconds")
        val to = seconds(args, "to_seconds")
        if (from != null && to != null) require(to > from) { "to_seconds must be after from_seconds" }
        val sheet = AgentVideo.sheet(
            this, item, count, from, to,
            tileSide = if (medium) 480 else 320,
            maxBytes = ToolResult.MAX_IMAGE_BYTES - 10_000,
            budgetMs = 8_000,
        )
        val tenths = ((to ?: sheet.durationMs) - (from ?: 0)) < 20_000
        val frames = JSONArray()
        sheet.frames.forEach { f ->
            frames.put(JSONObject().put("frame", f.number).put("at", AgentVideo.clock(f.atMs, tenths)).put("ms", f.atMs))
        }
        ToolResult.withImages(JSONObject()
            .put("video", itemJson(item))
            .put("length", AgentVideo.clock(sheet.durationMs))
            .put("frames", frames)
            .put("layout", "${AgentVideo.columns(count)} per row, left to right, top to bottom")
            .apply { if (!sheet.exact) put("note", "Some frames are the nearest key frame, so their times are approximate.") },
            listOf(ToolResult.Image(sheet.jpeg, "image/jpeg")))
    }

    private val videoClip = AgentTool(
        name = "video_clip",
        title = "Get a video file",
        description = "Sends the video file itself as an MP4 (an embedded resource), copied without re-encoding and without " +
            "its location data. Through Agent Bridge 0.14.0 or later it can be up to 10 MB, often a whole phone video of " +
            "30 to 60 seconds; older agent apps get at most about 280 KB. Use it when you can open video files (for example " +
            "with ffmpeg in a sandbox); otherwise use video_frames. If the answer says the file stops before the end " +
            "(\"toTheEnd\": false), ask again from where it stopped. For speech, video_audio is far smaller.",
        inputSchema = schema {
            string("id", "A video id from find_photos (like ms:video:123)", required = true)
            integer("from_seconds", "Where to start (default 0); the file starts at the key frame at or before it", min = 0)
            integer("to_seconds", "Where to stop (default the end, or as far as fits)", min = 1)
            boolean("sound", "Include the sound (default true)")
        },
    ) { args ->
        needMedia()
        val item = video(args)
        val from = seconds(args, "from_seconds") ?: 0L
        val to = seconds(args, "to_seconds")
        if (to != null) require(to > from) { "to_seconds must be after from_seconds" }
        val limit = AgentTools.resultLimitBytes() - 20_000
        val clip = AgentVideo.clip(this, item, from, to, args.optBoolean("sound", true), maxBytes = limit)
        val stoppedAt = clip.startMs + clip.lengthMs
        ToolResult.withFiles(JSONObject()
            .put("video", itemJson(item))
            .put("from", AgentVideo.clock(clip.startMs, true))
            .put("to", AgentVideo.clock(stoppedAt, true))
            .put("seconds", Math.round(clip.lengthMs / 100.0) / 10.0)
            .put("bytes", clip.bytes.size)
            .put("sound", clip.withSound)
            .put("toTheEnd", clip.toTheEnd)
            .put("mimeType", "video/mp4")
            .apply {
                if (!clip.toTheEnd && (to == null || stoppedAt < to - 500)) {
                    put("next", "The file stops at ${AgentVideo.clock(stoppedAt, true)} to stay under ${limit / 1000} KB. " +
                        "Call again with from_seconds ${stoppedAt / 1000} for the rest.")
                }
            },
            listOf(ToolResult.File(clip.bytes, "video/mp4", "lumora://video/${item.id}/clip.mp4?from=${AgentVideo.clock(clip.startMs, true)}&to=${AgentVideo.clock(stoppedAt, true)}")),
            maxBytes = AgentTools.resultLimitBytes())
    }

    private val videoAudio = AgentTool(
        name = "video_audio",
        title = "Get a video's sound",
        description = "Sends just the sound track of a video as an audio file (usually AAC in an .m4a, copied without " +
            "re-encoding, about 1 MB a minute), as an embedded resource. Use it to transcribe speech yourself, for " +
            "example with Whisper. Through Agent Bridge 0.14.0 or later it can be up to 10 MB (several minutes); older " +
            "agent apps get at most about 280 KB. If \"toTheEnd\" is false, ask again from where it stopped.",
        inputSchema = schema {
            string("id", "A video id from find_photos (like ms:video:123)", required = true)
            integer("from_seconds", "Where to start (default 0)", min = 0)
            integer("to_seconds", "Where to stop (default the end, or as far as fits)", min = 1)
        },
    ) { args ->
        needMedia()
        val item = video(args)
        val from = seconds(args, "from_seconds") ?: 0L
        val to = seconds(args, "to_seconds")
        if (to != null) require(to > from) { "to_seconds must be after from_seconds" }
        val limit = AgentTools.resultLimitBytes() - 20_000
        val audio = AgentVideo.audio(this, item, from, to, maxBytes = limit)
            ?: return@AgentTool ToolResult.json(JSONObject().put("video", itemJson(item)).put("sound", false)
                .put("note", "This video has no sound track (or none after that point)."))
        val stoppedAt = audio.startMs + audio.lengthMs
        ToolResult.withFiles(JSONObject()
            .put("video", itemJson(item))
            .put("from", AgentVideo.clock(audio.startMs, true))
            .put("to", AgentVideo.clock(stoppedAt, true))
            .put("seconds", Math.round(audio.lengthMs / 100.0) / 10.0)
            .put("bytes", audio.bytes.size)
            .put("toTheEnd", audio.toTheEnd)
            .put("mimeType", audio.mimeType)
            .apply {
                if (!audio.toTheEnd && (to == null || stoppedAt < to - 500)) {
                    put("next", "The file stops at ${AgentVideo.clock(stoppedAt, true)} to stay under ${limit / 1000} KB. " +
                        "Call again with from_seconds ${stoppedAt / 1000} for the rest.")
                }
            },
            listOf(ToolResult.File(audio.bytes, audio.mimeType, "lumora://video/${item.id}/audio.m4a?from=${AgentVideo.clock(audio.startMs, true)}&to=${AgentVideo.clock(stoppedAt, true)}")),
            maxBytes = AgentTools.resultLimitBytes())
    }

    private val videoTranscript = AgentTool(
        name = "video_transcript",
        title = "Transcribe a video",
        description = "Gives you the words spoken in a video (up to its first 5 minutes), transcribed on the phone by " +
            "Android's on-device speech recognizer. Long videos take a while: if the answer says working, call again " +
            "with the same arguments after about 15 seconds. Needs Settings > AI agents > Transcribe videos in Lumora.",
        inputSchema = schema {
            string("id", "A video id from find_photos (like ms:video:123)", required = true)
            string("language", "The spoken language as a BCP 47 tag, like en-IN or hi-IN (default the phone's language)")
        },
    ) { args ->
        if (!AgentPrefs(this).transcripts) {
            return@AgentTool ToolResult.error("Transcripts are off. The user can turn on Transcribe videos in Lumora's Settings > AI agents.")
        }
        VideoTranscripts.unavailable(this)?.let { return@AgentTool ToolResult.error(it) }
        needMedia()
        val item = video(args)
        val language = args.optString("language").trim().ifEmpty { null }
        val job = VideoTranscripts.transcript(this, item, language, waitMs = readBudgetMs)
        val out = JSONObject().put("video", itemJson(item))
        when {
            !job.done -> ToolResult.json(out.put("status", "working")
                .put("note", "Still transcribing on the phone. Call video_transcript again with the same arguments in about 15 seconds."))
            job.error != null -> ToolResult.error(job.error!!)
            else -> ToolResult.json(out.put("status", "done")
                .put("transcript", job.text.ifEmpty { "" })
                .put("covered", AgentVideo.clock(job.coveredMs))
                .apply {
                    if (job.coveredMs == 0L) put("note", "This video has no sound track.")
                    else if (job.text.isEmpty()) put("note", "No speech was recognised.")
                    if (job.cut) put("cut", "Only the first ${VideoTranscripts.MAX_AUDIO_MS / 60_000} minutes were transcribed.")
                })
        }
    }

    private val onThisDay = AgentTool(
        name = "on_this_day",
        title = "On this day",
        description = "Photos and videos taken on this month and day in earlier years (today unless a date is given), " +
            "grouped by year, newest first. Screenshots are left out.",
        inputSchema = schema {
            string("date", "A day like 2026-12-17 (default today)")
            integer("limit", "Most items to return (default 30)", min = 1, max = 100)
        },
    ) { args ->
        needMedia()
        val day = parseDate(args.optString("date"), "date") ?: LocalDate.now(zone)
        val hits = AgentDaily.onThisDay(this, AgentMedia.all(this), day)
        val limit = args.optInt("limit", 30).coerceIn(1, 100)
        val years = JSONObject()
        hits.groupBy { Instant.ofEpochSecond(it.dateSeconds).atZone(zone).year }.forEach { (y, list) -> years.put(y.toString(), list.size) }
        ToolResult.json(JSONObject()
            .put("day", day.toString())
            .put("total", hits.size)
            .put("byYear", years)
            .put("items", JSONArray().apply { hits.take(limit).forEach { put(itemJson(it)) } }))
    }

    private val photoLocation = AgentTool(
        name = "photo_location",
        title = "Where a photo was taken",
        description = "Where one photo was taken, from its own location data: \"lat,lng\" (which Pinpoint's " +
            "start_navigation takes as place_id) and a place name when the phone can look it up.",
        inputSchema = schema { string("id", "Photo id from find_photos", required = true) },
    ) { args ->
        needMedia()
        if (!AgentPrefs(this).places) return@AgentTool ToolResult.error("Photo locations are off in Lumora's Settings > AI agents.")
        if (!canReadLocation()) return@AgentTool ToolResult.error("Lumora doesn't have Android's photo location permission. Turn on \"Where photos were taken\" in Lumora's Settings > AI agents.")
        val id = args.optString("id").trim()
        val item = resolve(listOf(id)).first.firstOrNull() ?: return@AgentTool ToolResult.error("No photo with id $id")
        if (item.isVideo) return@AgentTool ToolResult.error("Videos don't carry a location Lumora can read; pick a photo.")
        MediaIndex.ensureLocations(this, listOf(item), 5_000)
        val loc = MediaIndex.location(this, item)
            ?: return@AgentTool ToolResult.json(JSONObject().put("id", id).put("hasLocation", false)
                .put("note", "This photo has no location saved in it."))
        val latLng = "%.6f,%.6f".format(java.util.Locale.ROOT, loc.first, loc.second)
        ToolResult.json(JSONObject()
            .put("id", id)
            .put("hasLocation", true)
            .put("latLng", latLng)
            .put("place", Places.describe(this, loc.first, loc.second) ?: JSONObject.NULL)
            .put("taken", localTime(item.dateSeconds)))
    }

    // ------------------------------------------------------------------------------------------ Clean up

    private val findClutter = AgentTool(
        name = "find_clutter",
        title = "Find clutter",
        description = "Finds what could be cleared: duplicates (exact copies; the oldest copy is listed first and " +
            "should be kept), large_videos, or old_screenshots. Returns ids and how much space they take. It deletes " +
            "nothing; move_to_trash does, after the user agrees.",
        inputSchema = schema {
            string("what", "duplicates, large_videos or old_screenshots", required = true)
            integer("limit", "Most groups or items (default 20)", min = 1, max = 100)
            integer("min_mb", "For large_videos: smallest size in MB (default 100)", min = 1)
            integer("older_than_days", "For old_screenshots: age in days (default 90)", min = 1)
        },
    ) { args ->
        needMedia()
        val items = AgentMedia.all(this)
        val limit = args.optInt("limit", 20).coerceIn(1, 100)
        fun mb(bytes: Long) = Math.round(bytes / 104857.6) / 10.0
        when (args.optString("what").trim().lowercase()) {
            "duplicates" -> {
                val groups = Cleanup.duplicateGroups(this, items, limit)
                val extraBytes = groups.sumOf { g -> g.drop(1).sumOf { it.sizeBytes } }
                ToolResult.json(JSONObject()
                    .put("groups", JSONArray().apply {
                        groups.forEach { g ->
                            put(JSONObject().put("keep", g.first().id).put("copies", JSONArray(g.drop(1).map { it.id }))
                                .put("items", JSONArray().apply { g.forEach { put(itemJson(it)) } }))
                        }
                    })
                    .put("copiesCount", groups.sumOf { it.size - 1 })
                    .put("spaceSavedMB", mb(extraBytes)))
            }
            "large_videos" -> {
                val min = args.optInt("min_mb", 100).toLong() * 1024 * 1024
                val list = Cleanup.largeVideos(items, min, limit)
                ToolResult.json(JSONObject().put("items", JSONArray().apply { list.forEach { put(itemJson(it)) } })
                    .put("totalMB", mb(list.sumOf { it.sizeBytes })))
            }
            "old_screenshots" -> {
                val list = Cleanup.oldScreenshots(items, args.optInt("older_than_days", 90), limit)
                ToolResult.json(JSONObject().put("items", JSONArray().apply { list.forEach { put(itemJson(it)) } })
                    .put("totalMB", mb(list.sumOf { it.sizeBytes })))
            }
            else -> ToolResult.error("what must be duplicates, large_videos or old_screenshots")
        }
    }

    private val listTrash = AgentTool(
        name = "list_trash",
        title = "List Trash",
        description = "Photos and videos in Android's Trash (kept 30 days), most recently trashed first, with the trash id " +
            "restore_from_trash takes.",
        inputSchema = schema { integer("limit", "Most items (default 30)", min = 1, max = 200) },
    ) { args ->
        needMedia()
        val list = AgentActions.trashed(this, args.optInt("limit", 30).coerceIn(1, 200))
        ToolResult.json(JSONObject().put("items", JSONArray().apply {
            list.forEach { (uri, name) -> put(JSONObject().put("trashId", uri.toString()).put("name", name)) }
        }))
    }

    private val indexPhotos = AgentTool(
        name = "index_photos",
        title = "Check more photos",
        description = "Lets Lumora spend up to `seconds` checking more photos (newest first) for where they were taken " +
            "(what=places) or the words in them (what=text), so place and text searches cover more. Safe to repeat.",
        inputSchema = schema {
            string("what", "places or text", required = true)
            integer("seconds", "How long to work (default 60)", min = 5, max = 80)
        },
        readOnly = false,
    ) { args ->
        needMedia()
        val prefs = AgentPrefs(this)
        val photos = AgentMedia.all(this).filter { !it.isVideo }
        val budget = args.optInt("seconds", 60).coerceIn(5, 80) * 1000L
        val p = when (args.optString("what").trim().lowercase()) {
            "places", "place", "location" -> {
                if (!prefs.places) return@AgentTool ToolResult.error("Photo locations are off in Lumora's Settings > AI agents.")
                if (!canReadLocation()) return@AgentTool ToolResult.error("Lumora doesn't have Android's photo location permission.")
                MediaIndex.ensureLocations(this, photos, budget)
            }
            "text", "words" -> {
                if (!prefs.readText) return@AgentTool ToolResult.error("Reading words in photos is off in Lumora's Settings > AI agents.")
                MediaIndex.ensureText(this, photos, budget)
            }
            else -> return@AgentTool ToolResult.error("what must be places or text")
        }
        ToolResult.json(JSONObject().put("checked", p.done).put("ofPhotos", p.total).put("complete", p.done >= p.total))
    }

    // ------------------------------------------------------------------------------------------ Organise

    private val createAlbum = AgentTool(
        name = "create_album",
        title = "Create an album",
        description = "Creates an album and optionally adds photos to it. where \"lumora\" (default) makes a Lumora album: " +
            "it groups photos without touching files, but other apps and Android's photo picker don't see it. where " +
            "\"phone\" makes a real folder (Pictures/<name> by default, or inside parent) that every gallery, app and " +
            "Android's photo picker lists; it needs ids_csv, because Android only shows a folder once it holds a photo. " +
            "Photos go into a phone folder as copies by default (originals stay where they are); mode \"move\" moves " +
            "them instead, and Android may ask the user on the phone to allow it. Ask the user in chat where they want it " +
            "if they haven't said.",
        inputSchema = schema {
            string("name", "Album name", required = true)
            string("ids_csv", "Photo or video ids to add, separated by commas")
            string("where", "lumora (default) or phone (a real folder other apps and pickers see)")
            string("parent", "For where phone: Pictures (default), DCIM, or a folder inside them like Pictures/Edits")
            string("mode", "For where phone: copy (default, originals stay) or move")
        },
        readOnly = false,
    ) { args ->
        needMedia()
        val name = args.optString("name").trim().take(80)
        require(name.isNotEmpty()) { "name is empty" }
        val wanted = args.optString("ids_csv").split(',').map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        require(wanted.size <= 500) { "At most 500 ids at once" }
        val where = args.optString("where").trim().lowercase().ifEmpty { "lumora" }
        require(where == "lumora" || where == "phone") { "where must be lumora or phone" }
        val (found, missing) = if (wanted.isEmpty()) emptyList<AgentItem>() to emptyList() else resolve(wanted)
        if (where == "phone") {
            val move = parseMode(args)
            require(found.isNotEmpty()) {
                if (wanted.isEmpty()) "A phone album is a folder, and Android only shows it once it holds a photo. Give ids_csv."
                else "None of those ids are photos Lumora can see."
            }
            val target = AgentPhoneAlbums.newTarget(args.optString("parent"), name, AgentMedia.hiddenFolders(AgentMedia.library(this)))
            return@AgentTool phoneOutcome(AgentPhoneAlbums.put(this, found, target, move), target, missing)
        }
        var albumKey = ""
        saveLibrary { lib ->
            val (next, album) = lib.createAlbum(name, found.map { it.id })
            albumKey = album.key
            next
        }
        ToolResult.json(JSONObject().put("id", albumKey).put("name", name).put("where", "lumora").put("added", found.size)
            .apply { if (missing.isNotEmpty()) put("notFound", JSONArray(missing)) })
    }

    private fun parseMode(args: JSONObject): Boolean {
        val mode = args.optString("mode").trim().lowercase().ifEmpty { "copy" }
        require(mode == "copy" || mode == "move") { "mode must be copy or move" }
        return mode == "move"
    }

    private fun phoneOutcome(o: AgentPhoneAlbums.Outcome, target: com.aman.lumora.PhoneAlbums.Target, missing: List<String>): ToolResult {
        val base = JSONObject().put("name", target.name).put("where", "phone").put("folder", target.relativePath)
            .apply { if (missing.isNotEmpty()) put("notFound", JSONArray(missing)) }
        return when (o) {
            is AgentPhoneAlbums.Outcome.Failed -> ToolResult.error(o.message)
            is AgentPhoneAlbums.Outcome.AskedOnPhone -> ToolResult.json(base.put("waitingOnPhone", true).put("note", o.note))
            is AgentPhoneAlbums.Outcome.Done -> {
                AgentPhoneAlbums.idOf(this, target.relativePath)?.let { base.put("id", it) }
                ToolResult.json(base.put("added", o.result.done).put("note", o.summary).apply {
                    if (o.result.skipped > 0) put("alreadyThere", o.result.skipped)
                    if (o.result.copiedInstead > 0) put("copiedInstead", o.result.copiedInstead)
                    if (o.result.failedKeys.isNotEmpty()) put("failed", JSONArray(o.result.failedKeys))
                })
            }
        }
    }

    private val addToAlbum = AgentTool(
        name = "add_to_album",
        title = "Add to an album",
        description = "Adds photos or videos to an album from list_albums or create_album. A Lumora album (id starting " +
            "lumora:) only groups them; files don't move. A phone album (id starting device:) is a real folder: photos go " +
            "in as copies by default, or mode \"move\" moves them (Android may ask the user on the phone). Folders " +
            "outside Pictures, DCIM and Movies may need All files access.",
        inputSchema = schema {
            string("album_id", "An album id from list_albums or create_album", required = true)
            string("ids_csv", "Photo or video ids, separated by commas", required = true)
            string("mode", "For a phone album: copy (default, originals stay) or move")
        },
        readOnly = false,
    ) { args -> changeAlbum(args, add = true) }

    private val removeFromAlbum = AgentTool(
        name = "remove_from_album",
        title = "Remove from an album",
        description = "Takes photos or videos out of a Lumora album. The photos themselves stay on the phone.",
        inputSchema = schema {
            string("album_id", "A Lumora album id from list_albums", required = true)
            string("ids_csv", "Photo or video ids, separated by commas", required = true)
        },
        readOnly = false,
    ) { args -> changeAlbum(args, add = false) }

    private fun changeAlbum(args: JSONObject, add: Boolean): ToolResult {
        needMedia()
        val albumId = args.optString("album_id").trim()
        val wanted = args.optString("ids_csv").split(',').map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        require(wanted.isNotEmpty()) { "ids_csv is empty" }
        require(wanted.size <= 500) { "At most 500 ids at once" }
        val library = AgentMedia.library(this)
        if (albumId.startsWith("device:")) {
            if (!add) return ToolResult.error("Phone albums are folders; to take a photo out, move it elsewhere in Lumora or use move_to_trash.")
            val move = parseMode(args)
            val target = AgentPhoneAlbums.existingTarget(albumId, AgentMedia.all(this, library))
                ?: return ToolResult.error("No phone album with id $albumId that agents can see. Use list_albums.")
            val (found, missing) = resolve(wanted)
            if (found.isEmpty()) return ToolResult.error("None of those ids are photos Lumora can see.")
            return phoneOutcome(AgentPhoneAlbums.put(this, found, target, move), target, missing)
        }
        val album = library.albums.firstOrNull { it.key == albumId }
            ?: return ToolResult.error("No Lumora album with id $albumId")
        val (found, missing) = resolve(wanted)
        val keys = found.map { it.id }
        saveLibrary { lib -> if (add) lib.addTo(album.id, keys) else lib.removeFrom(album.id, keys) }
        return ToolResult.json(JSONObject().put("album", album.name).put(if (add) "added" else "removed", keys.size)
            .apply { if (missing.isNotEmpty()) put("notFound", JSONArray(missing)) })
    }

    // ------------------------------------------------------------------------------------------ Actions

    private val moveToTrash = AgentTool(
        name = "move_to_trash",
        title = "Move to Trash",
        description = "Moves photos or videos to Android's Trash, where they stay 30 days and restore_from_trash can bring " +
            "them back. Get the user's OK in chat first. Android may show its own confirmation on the phone.",
        inputSchema = schema { string("ids_csv", "Photo or video ids, separated by commas (at most 200)", required = true) },
        readOnly = false,
    ) { args ->
        needMedia()
        val wanted = args.optString("ids_csv").split(',').map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        require(wanted.isNotEmpty()) { "ids_csv is empty" }
        require(wanted.size <= 200) { "At most 200 ids at once" }
        val (found, missing) = resolve(wanted)
        if (found.isEmpty()) return@AgentTool ToolResult.error("None of those ids are photos Lumora can see.")
        outcome(AgentActions.trash(this, found)) { if (missing.isNotEmpty()) put("notFound", JSONArray(missing)) }
    }

    private val restoreFromTrash = AgentTool(
        name = "restore_from_trash",
        title = "Restore from Trash",
        description = "Takes items out of Android's Trash, by the trash ids list_trash gives.",
        inputSchema = schema { string("trash_ids_csv", "Trash ids from list_trash, separated by commas", required = true) },
        readOnly = false,
    ) { args ->
        val uris = args.optString("trash_ids_csv").split(',').map { it.trim() }.filter { it.startsWith("content://") }
            .distinct().map { Uri.parse(it) }
        require(uris.isNotEmpty()) { "No trash ids given" }
        outcome(AgentActions.restore(this, uris))
    }

    private val setFavourite = AgentTool(
        name = "set_favourite",
        title = "Mark as favourite",
        description = "Marks photos or videos as favourites (or takes the mark off). Easy to undo.",
        inputSchema = schema {
            string("ids_csv", "Photo or video ids, separated by commas", required = true)
            boolean("favourite", "true to mark (default), false to unmark")
        },
        readOnly = false,
    ) { args ->
        needMedia()
        val wanted = args.optString("ids_csv").split(',').map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        require(wanted.isNotEmpty()) { "ids_csv is empty" }
        require(wanted.size <= 200) { "At most 200 ids at once" }
        val (found, missing) = resolve(wanted)
        if (found.isEmpty()) return@AgentTool ToolResult.error("None of those ids are photos Lumora can see.")
        outcome(AgentActions.favourite(this, found, args.optBoolean("favourite", true))) {
            if (missing.isNotEmpty()) put("notFound", JSONArray(missing))
        }
    }

    private val setWallpaper = AgentTool(
        name = "set_wallpaper",
        title = "Set as wallpaper",
        description = "Sets a photo as the home screen, lock screen or both wallpaper. The old wallpaper isn't kept, so " +
            "get the user's OK in chat first. Only works when the user allowed it in Lumora's Settings > AI agents.",
        inputSchema = schema {
            string("id", "Photo id", required = true)
            string("where", "home, lock or both (default both)")
        },
        readOnly = false,
    ) { args ->
        needMedia()
        val id = args.optString("id").trim()
        val item = resolve(listOf(id)).first.firstOrNull() ?: return@AgentTool ToolResult.error("No photo with id $id")
        outcome(AgentActions.setWallpaper(this, item, args.optString("where").ifBlank { "both" }))
    }

    private val shareToWhatsApp = AgentTool(
        name = "share_to_whatsapp",
        title = "Share to WhatsApp",
        description = "Gets up to 10 photos ready to send in WhatsApp, to a number (from Contacts' search_contacts) or a " +
            "chat the user picks, with an optional caption. Puts a notification on the phone; nothing is sent until the " +
            "user taps it and then Send in WhatsApp. Get the user's OK in chat first.",
        inputSchema = schema {
            string("ids_csv", "Photo or video ids, separated by commas (at most 10)", required = true)
            string("number", "Phone number to send to; leave out to let the user pick the chat")
            string("caption", "Text to go with the photos")
        },
        readOnly = false,
    ) { args ->
        needMedia()
        val wanted = args.optString("ids_csv").split(',').map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        require(wanted.isNotEmpty()) { "ids_csv is empty" }
        require(wanted.size <= 10) { "At most 10 at once" }
        val (found, missing) = resolve(wanted)
        if (found.isEmpty()) return@AgentTool ToolResult.error("None of those ids are photos Lumora can see.")
        outcome(AgentActions.shareToWhatsApp(this, found, args.optString("number").trim().ifEmpty { null },
            args.optString("caption").trim().take(1000).ifEmpty { null })) {
            if (missing.isNotEmpty()) put("notFound", JSONArray(missing))
        }
    }

    private val listMemoryBookAlbums = AgentTool(
        name = "list_memorybook_albums",
        title = "List MemoryBook albums",
        description = "MemoryBook albums the user can add pages to (theirs and ones shared with them as editor or " +
            "contributor), with the id share_to_memorybook takes. Needs the user signed in to MemoryBook in Lumora's Settings.",
    ) { _ ->
        if (MemoryBook.signedInEmail() == null) return@AgentTool ToolResult.error("Not signed in to MemoryBook. The user can sign in in Lumora's Settings > MemoryBook.")
        val list = try { MemoryBook.albums() } catch (e: Exception) { return@AgentTool ToolResult.error(e.message ?: "Couldn't read MemoryBook albums") }
        ToolResult.json(JSONObject().put("signedInAs", MemoryBook.signedInEmail()).put("albums", JSONArray().apply {
            list.forEach { put(JSONObject().put("id", it.id).put("title", it.title).put("role", it.role)) }
        }))
    }

    private val shareToMemoryBook = AgentTool(
        name = "share_to_memorybook",
        title = "Add to MemoryBook",
        description = "Adds up to 30 photos to a MemoryBook album as new pages at the end (up to 4 a page, oldest " +
            "first, keeping when and where each was taken). With album_id (from list_memorybook_albums) Lumora uploads " +
            "them in the background and shows a notification when done; people the album is shared with will see the " +
            "pages. Without album_id it puts a notification on the phone that opens the share sheet instead. Get the " +
            "user's OK in chat first, naming the album. The phone then asks the user too, and nothing happens unless " +
            "they say yes within 2 minutes.",
        inputSchema = schema {
            string("ids_csv", "Photo ids, separated by commas (at most 30)", required = true)
            string("album_id", "MemoryBook album id from list_memorybook_albums")
        },
        readOnly = false,
        confirm = { args -> askMemoryBook(args) },
    ) { args ->
        val (found, missing) = memoryBookItems(args)
        val photos = found.filter { !it.isVideo }
        if (photos.isEmpty()) return@AgentTool ToolResult.error("None of those ids are photos Lumora can see.")
        val albumId = args.optString("album_id").trim()
        if (albumId.isEmpty()) {
            return@AgentTool outcome(AgentActions.shareToMemoryBook(this, photos)) {
                if (missing.isNotEmpty()) put("notFound", JSONArray(missing))
                if (photos.size < found.size) put("videosLeftOut", found.size - photos.size)
            }
        }
        if (MemoryBook.signedInEmail() == null) return@AgentTool ToolResult.error("Not signed in to MemoryBook. The user can sign in in Lumora's Settings > MemoryBook.")
        val album = try { MemoryBook.albums() } catch (e: Exception) { return@AgentTool ToolResult.error(e.message ?: "Couldn't read MemoryBook albums") }
            .firstOrNull { it.id == albumId }
            ?: return@AgentTool ToolResult.error("No MemoryBook album with id $albumId that this account can add to.")
        val prepared = photos.mapNotNull { runCatching { MemoryBook.prepare(this, it.uri, it.mimeType) }.getOrNull() }
        if (prepared.isEmpty()) return@AgentTool ToolResult.error("Lumora couldn't read those photos.")
        MemoryBookUploads.start(this, album, prepared)
        ToolResult.json(JSONObject().put("started", true).put("album", album.title).put("photos", prepared.size)
            .put("note", "Uploading in the background; a notification on the phone says when the pages are added.")
            .apply {
                if (missing.isNotEmpty()) put("notFound", JSONArray(missing))
                if (photos.size < found.size) put("videosLeftOut", found.size - photos.size)
                if (prepared.size < photos.size) put("unreadable", photos.size - prepared.size)
            })
    }

    private fun memoryBookItems(args: JSONObject): Pair<List<AgentItem>, List<String>> {
        needMedia()
        val wanted = args.optString("ids_csv").split(',').map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        require(wanted.isNotEmpty()) { "ids_csv is empty" }
        require(wanted.size <= 30) { "At most 30 at once" }
        return resolve(wanted)
    }

    /**
     * The question the phone asks before share_to_memorybook runs. It names the album, so it reads the album list;
     * anything that would stop the upload is thrown here, and the user isn't asked for nothing.
     */
    private fun askMemoryBook(args: JSONObject): String {
        val photos = memoryBookItems(args).first.count { !it.isVideo }
        require(photos > 0) { "None of those ids are photos Lumora can see." }
        val albumId = args.optString("album_id").trim()
        if (albumId.isEmpty()) return AskWording.memoryBookPick(photos)
        require(MemoryBook.signedInEmail() != null) { "Not signed in to MemoryBook. The user can sign in in Lumora's Settings > MemoryBook." }
        val albums = requireNotNull(runBlocking { withTimeoutOrNull(10_000) { MemoryBook.albums() } }) { "Couldn't read MemoryBook albums" }
        val album = requireNotNull(albums.firstOrNull { it.id == albumId }) {
            "No MemoryBook album with id $albumId that this account can add to."
        }
        return AskWording.memoryBookAdd(album.title, photos)
    }
}
