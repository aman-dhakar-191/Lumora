// One run at a time, whether it was started by a button or by the phone charging on Wi-Fi.
package com.aman.lumora.backup

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.coroutines.coroutineContext

data class RunStatus(
    val running: Boolean = false,
    val title: String = "",
    val done: Int = 0,
    val total: Int = 0,
    /** What the last run came to. */
    val result: String = ""
)

object BackupRunner {
    val status = MutableStateFlow(RunStatus())
    private val mutex = Mutex()

    /** Backs up to the locations in [ids], or all of them; [onlyAutomatic] for the run made while charging. */
    suspend fun backUp(context: Context, ids: Set<String>? = null, onlyAutomatic: Boolean = false): String = run { keepGoing ->
        val locations = BackupStore.locations(context).filter { (ids == null || it.id in ids) && (!onlyAutomatic || it.auto) }
        if (locations.isEmpty()) return@run ""
        check(PhoneLibrary.hasLocationAccess(context)) { "Allow photo locations first, so backups keep them" }
        val hashes = BackupStore.hashes(context)
        val phone = PhoneLibrary.load(context)
        locations.map { location ->
            keepGoing()
            val message = try {
                BackupEngine.run(context, location, phone, hashes, keepGoing, ::progress)
            } catch (e: java.io.IOException) {
                e.message ?: "Couldn't back up"
            }
            BackupStore.update(context, location.id) { it.copy(lastRun = System.currentTimeMillis(), lastMessage = message) }
            if (locations.size > 1) "${location.name}: $message" else message
        }.joinToString("\n")
    }

    suspend fun restore(context: Context, includeDeleted: Boolean): String = run { keepGoing ->
        check(PhoneLibrary.hasFullAccess(context)) { "Allow access to all photos and videos first" }
        check(PhoneLibrary.hasLocationAccess(context)) { "Allow photo locations first" }
        RestoreEngine.run(context, BackupStore.locations(context), includeDeleted, keepGoing, ::progress)
    }

    private fun progress(title: String, done: Int, total: Int) {
        status.value = RunStatus(true, title, done, total)
    }

    private suspend fun run(work: (keepGoing: () -> Unit) -> String): String = mutex.withLock {
        withContext(Dispatchers.IO) {
            val job = coroutineContext
            status.value = RunStatus(running = true, title = "Starting")
            var result = "Stopped"
            try {
                result = work { job.ensureActive() }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                result = e.message ?: e.javaClass.simpleName
            } finally {
                status.value = RunStatus(result = result)
            }
            result
        }
    }
}
