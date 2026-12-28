package app.twopin.duo

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat

/**
 * Keeps one connection to the server open so that messages arrive at once, with or without location sharing.
 * The phone can sleep meanwhile: an answer of the server wakes it.
 */
class ChatService : Service() {
    private val network = object : ConnectivityManager.NetworkCallback() {
        private var first = true

        override fun onAvailable(network: Network) {
            if (!first) Chat.reconnect()
            first = false
        }
    }
    private var watching = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        Store.init(this)
        Chat.init(this)
        try {
            val type = if (Build.VERSION.SDK_INT >= 34) ServiceInfo.FOREGROUND_SERVICE_TYPE_REMOTE_MESSAGING else 0
            ServiceCompat.startForeground(this, 3, notification(), type)
        } catch (e: Exception) {
            Log.w(TAG, "Could not start the message service", e)
            stopSelf()
            return START_NOT_STICKY
        }
        if (Store.state.value.pairing == null) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (!watching) {
            watching = true
            getSystemService(ConnectivityManager::class.java)
                .registerDefaultNetworkCallback(network, Handler(Looper.getMainLooper()))
        }
        Chat.listen(this)
        return START_STICKY
    }

    private fun notification() = NotificationCompat.Builder(this, CHANNEL)
        .setSmallIcon(R.drawable.ic_notification)
        .setContentTitle("Ready for messages")
        .setOngoing(true)
        .setSilent(true)
        .setPriority(NotificationCompat.PRIORITY_MIN)
        .setContentIntent(
            PendingIntent.getActivity(this, 2, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE),
        )
        .build()

    override fun onCreate() {
        super.onCreate()
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, "Connection for messages", NotificationManager.IMPORTANCE_MIN),
        )
    }

    override fun onDestroy() {
        if (watching) getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(network)
        Chat.stopListening(this)
        super.onDestroy()
    }

    companion object {
        private const val TAG = "TwoPin"
        private const val CHANNEL = "connection"

        /** Android may refuse this from the background without the battery exemption. The next attempt follows by itself. */
        fun start(context: Context) {
            if (Store.state.value.pairing == null) return
            runCatching { ContextCompat.startForegroundService(context, Intent(context, ChatService::class.java)) }
                .onFailure { Log.w(TAG, "Message service not allowed right now") }
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, ChatService::class.java))
        }
    }
}
