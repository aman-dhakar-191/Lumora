package com.aman.lumora.memorybook

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import android.provider.OpenableColumns
import androidx.credentials.CredentialManager
import androidx.credentials.CustomCredential
import androidx.credentials.GetCredentialRequest
import androidx.credentials.exceptions.GetCredentialCancellationException
import androidx.credentials.exceptions.GetCredentialException
import androidx.credentials.exceptions.NoCredentialException
import androidx.exifinterface.media.ExifInterface
import com.aman.lumora.DateGuess
import com.aman.lumora.R
import com.google.android.libraries.identity.googleid.GetGoogleIdOption
import com.google.android.libraries.identity.googleid.GoogleIdTokenCredential
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.GoogleAuthProvider
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.Query
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.UUID

/**
 * Adds photos to MemoryBook (Aman's photo album site) the way the site itself does: Google sign-in on the same
 * Firebase project, photos to Cloudinary, pages in Firestore. Contract: MemoryBook's docs/lumora-upload.md.
 */
object MemoryBook {
    const val SITE = "https://memory-book-198de.web.app"
    private const val CONFIG_URL = "$SITE/app-config.json"

    class Problem(message: String) : Exception(message)

    data class Album(val id: String, val title: String, val role: String, val coverUrl: String?, val paper: String)

    /** One photo copied into Lumora's cache, with what MemoryBook keeps about it. */
    data class Prepared(
        val file: File,
        val mimeType: String,
        /** Local time it was taken, `yyyy-MM-ddTHH:mm:ss`, or null. */
        val taken: String?,
        val takenEpoch: Long?,
        val lat: Double?,
        val lng: Double?,
        /** Width and height as shown (after rotation). */
        val width: Int,
        val height: Int,
        val orientation: Int,
    )

    data class Result(val albumId: String, val title: String, val firstPage: Int, val pages: Int, val photos: Int, val failed: List<String>) {
        val link get() = "$SITE/#/$albumId/${firstPage + 1}"
    }

    private data class Config(val cloudName: String, val uploadPreset: String, val folderPrefix: String)

    private val auth get() = FirebaseAuth.getInstance()
    private val db get() = FirebaseFirestore.getInstance()

    fun signedInEmail(): String? = auth.currentUser?.email

    fun signOut(context: Context) {
        auth.signOut()
        context.getSharedPreferences("memorybook", Context.MODE_PRIVATE).edit().clear().apply()
    }

    /** Google sign-in with the account picker. Throws [Problem] with a message for the user. */
    suspend fun signIn(activity: Activity): String {
        val option = GetGoogleIdOption.Builder()
            .setFilterByAuthorizedAccounts(false)
            .setAutoSelectEnabled(false)
            .setServerClientId(activity.getString(R.string.default_web_client_id))
            .build()
        val request = GetCredentialRequest.Builder().addCredentialOption(option).build()
        val credential = try {
            CredentialManager.create(activity).getCredential(activity, request).credential
        } catch (e: GetCredentialCancellationException) {
            throw Problem("Sign-in was cancelled.")
        } catch (e: NoCredentialException) {
            throw Problem(setupOrNoAccount(e.message))
        } catch (e: GetCredentialException) {
            throw Problem(setupOrOther(e.message))
        }
        if (credential !is CustomCredential || credential.type != GoogleIdTokenCredential.TYPE_GOOGLE_ID_TOKEN_CREDENTIAL) {
            throw Problem("Google didn't return an account to sign in with.")
        }
        val token = GoogleIdTokenCredential.createFrom(credential.data).idToken
        try {
            auth.signInWithCredential(GoogleAuthProvider.getCredential(token, null)).await()
        } catch (e: Exception) {
            throw Problem(setupOrOther(e.message))
        }
        return auth.currentUser?.email ?: throw Problem("Signed in, but Google gave no email address.")
    }

    private const val SETUP =
        "Google sign-in isn't set up for Lumora yet. In Firebase (project mynote-d76ff), open the Android app com.aman.lumora " +
            "and add the SHA-1 90:1E:00:2E:86:3F:81:5F:EE:62:2E:7C:66:3A:84:41:64:50:E3:04, then try again in a few minutes."

    private fun looksLikeSetup(m: String?) = m != null && listOf("28444", "Developer console", "DEVELOPER_ERROR", "10:", "16:")
        .any { m.contains(it, ignoreCase = true) }

    private fun setupOrNoAccount(m: String?) =
        if (looksLikeSetup(m)) SETUP else "No Google account was offered. Add your Google account to the phone, or check that " +
            "Lumora's SHA-1 is added in Firebase. ($m)"

    private fun setupOrOther(m: String?) = if (looksLikeSetup(m)) SETUP else "Google sign-in failed: $m"

    private fun uid(): String = auth.currentUser?.uid ?: throw Problem("Sign in to MemoryBook in Lumora's Settings first.")

    // ------------------------------------------------------------------------------------------ Albums

    /** Albums this account can add pages to (owner, editor, contributor). */
    suspend fun albums(): List<Album> = withContext(Dispatchers.IO) {
        val user = auth.currentUser ?: throw Problem("Sign in to MemoryBook in Lumora's Settings first.")
        val email = user.email?.lowercase(Locale.ROOT)
        val albums = db.collection("albums")
        val out = LinkedHashMap<String, Album>()
        albums.whereEqualTo("ownerId", user.uid).get().await().documents.forEach { d ->
            out[d.id] = album(d.id, d.data, "owner")
        }
        if (email != null) {
            albums.whereArrayContains("sharedEmails", email).get().await().documents.forEach { d ->
                if (d.id in out) return@forEach
                val role = runCatching { albums.document(d.id).collection("access").document(email).get().await().getString("role") }.getOrNull()
                if (role in ADDERS) out[d.id] = album(d.id, d.data, role!!)
            }
        }
        albums.whereArrayContains("memberIds", user.uid).get().await().documents.forEach { d ->
            if (d.id in out) return@forEach
            val role = runCatching { albums.document(d.id).collection("members").document(user.uid).get().await().getString("role") }.getOrNull()
            if (role in ADDERS) out[d.id] = album(d.id, d.data, role!!)
        }
        out.values.sortedBy { it.title.lowercase() }
    }

    private val ADDERS = setOf("owner", "editor", "contributor")

    private fun album(id: String, data: Map<String, Any>?, role: String): Album {
        @Suppress("UNCHECKED_CAST")
        val theme = data?.get("theme") as? Map<String, Any>
        return Album(
            id = id,
            title = (data?.get("title") as? String)?.ifBlank { null } ?: "Untitled album",
            role = role,
            coverUrl = data?.get("coverUrl") as? String,
            paper = (theme?.get("paper") as? String)?.ifBlank { null } ?: "#fffdf8",
        )
    }

    suspend fun createAlbum(title: String): Album = withContext(Dispatchers.IO) {
        val uid = uid()
        val clean = title.trim().take(120).ifEmpty { throw Problem("The album needs a name.") }
        val ref = db.collection("albums").add(mapOf(
            "title" to clean, "coverUrl" to null, "ownerId" to uid, "memberIds" to emptyList<String>(),
            "linkView" to false, "createdAt" to FieldValue.serverTimestamp(),
        )).await()
        Album(ref.id, clean, "owner", null, "#fffdf8")
    }

    // ------------------------------------------------------------------------------------------ Prepare

    private fun canReadLocation(context: Context) = Build.VERSION.SDK_INT < 29 ||
        context.checkSelfPermission(Manifest.permission.ACCESS_MEDIA_LOCATION) == PackageManager.PERMISSION_GRANTED

    /** Copies [uri] into Lumora's cache and reads when and where it was taken. Call while the URI is readable. */
    fun prepare(context: Context, uri: Uri, fallbackMime: String? = null): Prepared {
        val resolver = context.contentResolver
        val mime = resolver.getType(uri) ?: fallbackMime ?: "image/jpeg"
        if (!mime.startsWith("image/")) throw Problem("Only photos can go into MemoryBook.")
        val dir = File(context.cacheDir, "memorybook").apply { mkdirs() }
        val file = File(dir, UUID.randomUUID().toString())
        resolver.openInputStream(uri)?.use { input -> file.outputStream().use { input.copyTo(it) } }
            ?: throw Problem("Couldn't read a photo.")
        if (file.length() > 60L * 1024 * 1024) {
            file.delete(); throw Problem("A photo is bigger than 60 MB.")
        }

        // Where it was taken: Android hides it in the copy unless Lumora asks for the original.
        var lat: Double? = null
        var lng: Double? = null
        var exifTaken: String? = null
        var orientation = ExifInterface.ORIENTATION_NORMAL
        runCatching {
            val exif = ExifInterface(file)
            orientation = exif.getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
            exifTaken = exif.getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL) ?: exif.getAttribute(ExifInterface.TAG_DATETIME)
            exif.latLong?.let { lat = it[0]; lng = it[1] }
        }
        if (lat == null && uri.authority == MediaStore.AUTHORITY && Build.VERSION.SDK_INT >= 29 && canReadLocation(context)) {
            runCatching {
                resolver.openInputStream(MediaStore.setRequireOriginal(uri))?.use { s ->
                    ExifInterface(s).latLong?.let { lat = it[0]; lng = it[1] }
                }
            }
        }
        if (lat == 0.0 && lng == 0.0) { lat = null; lng = null }

        // When it was taken: Android's own record first, then the photo's EXIF, then its file name.
        var takenEpoch: Long? = null
        if (uri.authority == MediaStore.AUTHORITY) {
            runCatching {
                resolver.query(uri, arrayOf(MediaStore.Images.Media.DATE_TAKEN), null, null, null)?.use { c ->
                    if (c.moveToFirst() && !c.isNull(0)) c.getLong(0).takeIf { it > 0 }?.let { takenEpoch = it / 1000 }
                }
            }
        }
        if (takenEpoch == null) {
            exifTaken?.let { s ->
                runCatching {
                    takenEpoch = LocalDateTime.parse(s.trim(), DateTimeFormatter.ofPattern("yyyy:MM:dd HH:mm:ss"))
                        .atZone(ZoneId.systemDefault()).toEpochSecond()
                }
            }
        }
        if (takenEpoch == null) {
            val fileName = runCatching {
                resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                    if (c.moveToFirst() && !c.isNull(0)) c.getString(0) else null
                }
            }.getOrNull() ?: uri.lastPathSegment.orEmpty()
            takenEpoch = DateGuess.fromName(fileName)
        }
        val taken = takenEpoch?.let {
            Instant.ofEpochSecond(it).atZone(ZoneId.systemDefault()).toLocalDateTime()
                .format(DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss"))
        }

        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.path, bounds)
        if (bounds.outWidth <= 0) {
            file.delete(); throw Problem("A file isn't a photo Lumora can read.")
        }
        val turned = orientation in setOf(ExifInterface.ORIENTATION_ROTATE_90, ExifInterface.ORIENTATION_ROTATE_270,
            ExifInterface.ORIENTATION_TRANSPOSE, ExifInterface.ORIENTATION_TRANSVERSE)
        return Prepared(
            file = file,
            mimeType = bounds.outMimeType ?: mime,
            taken = taken,
            takenEpoch = takenEpoch,
            lat = lat?.let { Math.round(it * 10_000) / 10_000.0 },
            lng = lng?.let { Math.round(it * 10_000) / 10_000.0 },
            width = if (turned) bounds.outHeight else bounds.outWidth,
            height = if (turned) bounds.outWidth else bounds.outHeight,
            orientation = orientation,
        )
    }

    // ------------------------------------------------------------------------------------------ Upload

    private suspend fun config(context: Context): Config = withContext(Dispatchers.IO) {
        val prefs = context.getSharedPreferences("memorybook", Context.MODE_PRIVATE)
        val json = try {
            val c = URL(CONFIG_URL).openConnection() as HttpURLConnection
            c.connectTimeout = 10_000; c.readTimeout = 10_000
            c.inputStream.use { it.readBytes().toString(Charsets.UTF_8) }.also { prefs.edit().putString("config", it).apply() }
        } catch (e: Exception) {
            prefs.getString("config", null) ?: throw Problem("Couldn't reach MemoryBook. Check the internet connection.")
        }
        val cl = JSONObject(json).getJSONObject("cloudinary")
        Config(cl.getString("cloudName"), cl.getString("uploadPreset"), cl.optString("folderPrefix", "memorybook/"))
    }

    /**
     * Adds [items] to the end of [album] as new pages, up to 4 photos a page, oldest first.
     * [progress] gets (done, total). Deletes the cached copies when done.
     */
    suspend fun upload(context: Context, album: Album, items: List<Prepared>, progress: (Int, Int) -> Unit): Result =
        withContext(Dispatchers.IO) {
            val uid = uid()
            try {
                val cfg = config(context)
                val albumRef = db.collection("albums").document(album.id)
                data class Done(val p: Prepared, val url: String, val path: String)
                val done = ArrayList<Done>()
                val failed = ArrayList<String>()
                val sorted = items.sortedBy { it.takenEpoch ?: Long.MAX_VALUE }
                sorted.forEachIndexed { i, p ->
                    progress(i, sorted.size)
                    try {
                        val original = p.file.readBytes()
                        val hash = MessageDigest.getInstance("SHA-256").digest(original).joinToString("") { "%02x".format(it) }
                        val record = albumRef.collection("photos").document(hash)
                        val existing = record.get().await()
                        val url = existing.getString("url")
                        val path = existing.getString("path")
                        if (existing.exists() && url != null && path != null) {
                            done += Done(p, url, path)
                        } else {
                            val (bytes, name) = smaller(p, original)
                            val reply = cloudinary(cfg, "${cfg.folderPrefix}${album.id}", bytes, name)
                            val newUrl = reply.getString("secure_url")
                            val newPath = reply.getString("public_id")
                            if (!newUrl.startsWith("https://res.cloudinary.com/")) throw Problem("Unexpected upload address")
                            record.set(mapOf("url" to newUrl, "path" to newPath, "createdBy" to uid,
                                "createdAt" to FieldValue.serverTimestamp())).await()
                            done += Done(p, newUrl, newPath)
                        }
                    } catch (e: Exception) {
                        failed += (e.message ?: e.javaClass.simpleName)
                    }
                }
                progress(sorted.size, sorted.size)
                if (done.isEmpty()) throw Problem("No photos were added. ${failed.firstOrNull() ?: ""}".trim())

                val last = albumRef.collection("pages").orderBy("order", Query.Direction.DESCENDING).limit(1).get().await()
                val first = (last.documents.firstOrNull()?.getLong("order")?.toInt() ?: -1) + 1
                val pages = done.chunked(4)
                pages.forEachIndexed { index, group ->
                    val ordered = if (group.size == 3) {
                        val widest = group.maxBy { it.p.width.toDouble() / it.p.height.coerceAtLeast(1) }
                        listOf(widest) + (group - widest)
                    } else group
                    val slots = LAYOUTS.getValue(ordered.size)
                    val elements = ordered.mapIndexed { n, d ->
                        val (x, y, w, h) = slots[n]
                        HashMap<String, Any>().apply {
                            put("id", UUID.randomUUID().toString()); put("type", "photo")
                            put("imageUrl", d.url); put("storagePath", d.path)
                            put("frame", "none"); put("filter", "none"); put("fit", "cover")
                            put("x", x); put("y", y); put("width", w); put("height", h); put("rotation", 0)
                            d.p.taken?.let { put("taken", it) }
                            if (d.p.lat != null && d.p.lng != null) { put("lat", d.p.lat); put("lng", d.p.lng) }
                        }
                    }
                    val page = HashMap<String, Any>().apply {
                        put("order", first + index)
                        put("elements", elements)
                        put("background", album.paper)
                        put("createdBy", uid)
                        put("createdAt", FieldValue.serverTimestamp())
                        group.mapNotNull { it.p.taken }.minOrNull()?.let { put("date", it.substring(0, 10)) }
                    }
                    albumRef.collection("pages").add(page).await()
                }
                if (album.coverUrl.isNullOrBlank() && album.role in setOf("owner", "editor")) {
                    runCatching { albumRef.update("coverUrl", done.first().url).await() }
                }
                Result(album.id, album.title, first, pages.size, done.size, failed)
            } finally {
                items.forEach { it.file.delete() }
            }
        }

    private val LAYOUTS = mapOf(
        1 to listOf(listOf(10, 10, 440, 570)),
        2 to listOf(listOf(10, 10, 440, 280), listOf(10, 300, 440, 280)),
        3 to listOf(listOf(10, 10, 440, 324), listOf(10, 344, 215, 235), listOf(235, 344, 215, 235)),
        4 to listOf(listOf(10, 10, 215, 280), listOf(235, 10, 215, 280), listOf(10, 300, 215, 280), listOf(235, 300, 215, 280)),
    )

    /** Like the site: longest side at most 2560 px, JPEG 90 (WebP when there's transparency). */
    private fun smaller(p: Prepared, original: ByteArray): Pair<ByteArray, String> {
        val kept = p.mimeType in setOf("image/jpeg", "image/png", "image/webp")
        if (kept && original.size < 4 * 1024 * 1024 && maxOf(p.width, p.height) <= 2560) {
            val ext = when (p.mimeType) { "image/png" -> "png"; "image/webp" -> "webp"; else -> "jpg" }
            return original to "photo.$ext"
        }
        var sample = 1
        while (maxOf(p.width, p.height) / (sample * 2) >= 2560) sample *= 2
        val decoded = BitmapFactory.decodeByteArray(original, 0, original.size, BitmapFactory.Options().apply { inSampleSize = sample })
            ?: throw Problem("Couldn't read a photo")
        var bitmap = rotate(decoded, p.orientation)
        val longest = maxOf(bitmap.width, bitmap.height)
        if (longest > 2560) {
            val s = 2560f / longest
            bitmap = Bitmap.createScaledBitmap(bitmap, (bitmap.width * s).toInt(), (bitmap.height * s).toInt(), true)
        }
        val out = ByteArrayOutputStream()
        return if (bitmap.hasAlpha()) {
            @Suppress("DEPRECATION")
            val format = if (Build.VERSION.SDK_INT >= 30) Bitmap.CompressFormat.WEBP_LOSSY else Bitmap.CompressFormat.WEBP
            bitmap.compress(format, 90, out)
            out.toByteArray() to "photo.webp"
        } else {
            bitmap.compress(Bitmap.CompressFormat.JPEG, 90, out)
            out.toByteArray() to "photo.jpg"
        }
    }

    private fun rotate(b: Bitmap, orientation: Int): Bitmap {
        val m = Matrix()
        when (orientation) {
            ExifInterface.ORIENTATION_ROTATE_90 -> m.postRotate(90f)
            ExifInterface.ORIENTATION_ROTATE_180 -> m.postRotate(180f)
            ExifInterface.ORIENTATION_ROTATE_270 -> m.postRotate(270f)
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> m.postScale(-1f, 1f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> m.postScale(1f, -1f)
            ExifInterface.ORIENTATION_TRANSPOSE -> { m.postRotate(90f); m.postScale(-1f, 1f) }
            ExifInterface.ORIENTATION_TRANSVERSE -> { m.postRotate(270f); m.postScale(-1f, 1f) }
            else -> return b
        }
        return Bitmap.createBitmap(b, 0, 0, b.width, b.height, m, true)
    }

    private fun cloudinary(cfg: Config, folder: String, bytes: ByteArray, name: String): JSONObject {
        val boundary = "----lumora" + UUID.randomUUID().toString().replace("-", "")
        val c = URL("https://api.cloudinary.com/v1_1/${cfg.cloudName}/image/upload").openConnection() as HttpURLConnection
        c.requestMethod = "POST"
        c.doOutput = true
        c.connectTimeout = 15_000
        c.readTimeout = 60_000
        c.setRequestProperty("Content-Type", "multipart/form-data; boundary=$boundary")
        DataOutputStream(c.outputStream).use { out ->
            fun field(k: String, v: String) {
                out.writeBytes("--$boundary\r\nContent-Disposition: form-data; name=\"$k\"\r\n\r\n")
                out.write(v.toByteArray(Charsets.UTF_8)); out.writeBytes("\r\n")
            }
            field("upload_preset", cfg.uploadPreset)
            field("folder", folder)
            out.writeBytes("--$boundary\r\nContent-Disposition: form-data; name=\"file\"; filename=\"$name\"\r\n")
            out.writeBytes("Content-Type: application/octet-stream\r\n\r\n")
            out.write(bytes)
            out.writeBytes("\r\n--$boundary--\r\n")
        }
        val code = c.responseCode
        val body = (if (code in 200..299) c.inputStream else c.errorStream)?.use { it.readBytes().toString(Charsets.UTF_8) } ?: ""
        val json = runCatching { JSONObject(body) }.getOrNull()
        if (code !in 200..299 || json == null) {
            throw Problem("Photo upload failed: " + (json?.optJSONObject("error")?.optString("message") ?: "HTTP $code"))
        }
        return json
    }
}
