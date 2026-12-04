package io.github.tivecs.pirecorder

import android.content.ComponentName
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.service.quicksettings.TileService

/** Process-wide recording state, shared by the service, the activity and the Quick Settings tile. */
object RecorderState {
    enum class Status { IDLE, RECORDING, SAVING }

    @Volatile
    var status: Status = Status.IDLE
        private set

    @Volatile
    var startedAtElapsed: Long = 0L
        private set

    private val listeners = mutableSetOf<(Status) -> Unit>()
    private val main = Handler(Looper.getMainLooper())

    fun update(context: Context, newStatus: Status, startedAt: Long = startedAtElapsed) {
        status = newStatus
        startedAtElapsed = startedAt
        try {
            TileService.requestListeningState(
                context, ComponentName(context, RecordTileService::class.java)
            )
        } catch (_: Exception) {
            // Tile not added / not allowed right now: nothing to refresh.
        }
        main.post { synchronized(listeners) { listeners.toList() }.forEach { it(newStatus) } }
    }

    fun addListener(l: (Status) -> Unit) = synchronized(listeners) { listeners += l }
    fun removeListener(l: (Status) -> Unit) = synchronized(listeners) { listeners -= l }
}
