package com.dzynova.netfusion.download

import android.content.Context
import com.dzynova.netfusion.model.DownloadStatus
import com.dzynova.netfusion.model.DownloadTask
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File

class DownloadRepository(context: Context) {

    private val file = File(context.filesDir, "downloads.json")
    private val gson = Gson()
    private val mutex = Mutex()
    private val listType = object : TypeToken<List<DownloadTask>>() {}.type

    private val _tasks = MutableStateFlow<List<DownloadTask>>(emptyList())
    val tasks: StateFlow<List<DownloadTask>> = _tasks.asStateFlow()

    suspend fun load() = withContext(Dispatchers.IO) {
        mutex.withLock {
            if (!file.exists()) return@withLock
            val parsed = runCatching {
                gson.fromJson<List<DownloadTask>>(file.readText(), listType)
            }.getOrDefault(emptyList())
            _tasks.value = parsed
                .map { task ->
                    // A process death leaves an active task marked as running. Surface it as
                    // paused, except scheduled tasks, which keep waiting for their start time.
                    val scheduled = task.scheduledAt != null
                    if (task.status == DownloadStatus.DOWNLOADING ||
                        task.status == DownloadStatus.PROBING ||
                        (task.status == DownloadStatus.QUEUED && !scheduled)
                    ) {
                        task.copy(status = DownloadStatus.PAUSED, autoResume = true)
                    } else {
                        task
                    }
                }
                .sortedByDescending { it.createdAt }
        }
    }

    suspend fun add(task: DownloadTask) = withContext(Dispatchers.IO) {
        mutex.withLock {
            _tasks.update { current -> listOf(task) + current.filterNot { it.id == task.id } }
            persistLocked()
        }
    }

    suspend fun update(id: String, transform: (DownloadTask) -> DownloadTask) =
        withContext(Dispatchers.IO) {
            mutex.withLock {
                var changed = false
                _tasks.update { current ->
                    current.map { task ->
                        if (task.id == id) {
                            val next = transform(task)
                            if (next != task) changed = true
                            next
                        } else {
                            task
                        }
                    }
                }
                if (changed) persistLocked()
            }
        }

    suspend fun remove(id: String) = withContext(Dispatchers.IO) {
        mutex.withLock {
            _tasks.update { current -> current.filterNot { it.id == id } }
            persistLocked()
        }
    }

    suspend fun find(id: String): DownloadTask? = _tasks.value.firstOrNull { it.id == id }

    suspend fun persistNow() = withContext(Dispatchers.IO) {
        mutex.withLock { persistLocked() }
    }

    private fun persistLocked() {
        runCatching {
            val tmp = File(file.parentFile, "downloads.json.tmp")
            tmp.writeText(gson.toJson(_tasks.value))
            if (file.exists()) file.delete()
            if (!tmp.renameTo(file)) {
                file.writeText(gson.toJson(_tasks.value))
                tmp.delete()
            }
        }
    }
}
