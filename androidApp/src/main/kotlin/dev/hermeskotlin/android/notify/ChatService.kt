package dev.hermeskotlin.android.notify

import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.util.Log
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import dev.hermeskotlin.core.connection.GatewayConnection
import dev.hermeskotlin.core.settings.SettingsStore
import dev.hermeskotlin.core.vscreen.VScreenController
import org.koin.android.ext.android.inject

/**
 * Keeps the process in the foreground during turns, armed phone control or Notifications anywhere, so
 * Android doesn't cut the gateway socket when the app is in the background. Its notification is one
 * constant, quiet line ([ChatNotifications.ongoing]), kept current by [ChatNotifier].
 *
 * A special-use service: data sync, the closest standard type, is capped at six hours a day.
 */
class ChatService : Service() {

    private val notifications: ChatNotifications by inject()
    private val connection: GatewayConnection by inject()
    private val settings: SettingsStore by inject()
    private val screenControl: VScreenController by inject()

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        ServiceCompat.startForeground(
            this,
            ChatNotifications.WORKING_ID,
            notifications.ongoing(
                connection.state.value,
                settings.settings.value?.pushAnywhere == true,
                screenControl.config.value.armed,
            ),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
        )
        if (wanted) {
            foregroundOwner = this
        } else {
            stopSelf(startId)
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        if (foregroundOwner === this) foregroundOwner = null
        super.onDestroy()
    }

    override fun onTimeout(startId: Int) {
        handleForegroundTimeout(startId)
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        handleForegroundTimeout(startId)
    }

    private fun handleForegroundTimeout(startId: Int) {
        Log.w("ChatService", "Foreground service timeout reached; stopping cleanly")
        wanted = false
        if (foregroundOwner === this) foregroundOwner = null
        stopSelf(startId)
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        // ChatNotifier and Service callbacks share the main thread. A pending start must enter
        // the foreground once even if disarming arrived first, or Android can kill the process.
        private var wanted = false
        private var foregroundOwner: ChatService? = null

        /** Returns false when Android refused to start it. */
        fun start(context: Context): Boolean = try {
            wanted = true
            ContextCompat.startForegroundService(context, Intent(context, ChatService::class.java))
            true
        } catch (e: Exception) {
            // Starting from the background is refused (e.g. a turn another client began while we
            // were away); the turn still runs, just without keeping the socket alive.
            Log.w("ChatService", "Couldn't start the foreground service", e)
            wanted = false
            false
        }

        fun stop(context: Context) {
            wanted = false
            if (foregroundOwner != null) {
                foregroundOwner = null
                context.stopService(Intent(context, ChatService::class.java))
            }
        }
    }
}
