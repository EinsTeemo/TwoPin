package app.twopin.duo

import android.Manifest
import android.annotation.SuppressLint
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.location.Location
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.google.android.gms.location.CurrentLocationRequest
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority
import com.google.android.gms.tasks.CancellationTokenSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import java.io.IOException
import kotlin.coroutines.resume

/**
 * Takes one position every X minutes and uploads it. Runs as a foreground service and holds a
 * partial wake lock, because alarms are limited to one per nine minutes while the phone dozes.
 */
class LocationService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var loop: Job? = null
    private var wakeLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        Store.init(this)
        Chat.init(this)
        try {
            ServiceCompat.startForeground(
                this, 1, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION,
            )
        } catch (e: Exception) {
            // Android refuses background starts without the "Allow all the time" permission.
            Log.w(TAG, "Could not start sharing", e)
            Store.update { it.copy(sendProblem = "Android stopped sharing. Open TwoPin to resume.") }
            stopSelf()
            return START_NOT_STICKY
        }
        if (!Store.state.value.sharing || Store.state.value.pairing == null) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (wakeLock == null) {
            wakeLock = getSystemService(PowerManager::class.java)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "twopin:interval")
                .apply { setReferenceCounted(false) }
        }
        // Every start (first start or changed interval) sends now and begins a fresh rhythm.
        loop?.cancel()
        loop = scope.launch { run() }
        running = true
        return START_STICKY
    }

    private suspend fun run() {
        while (true) {
            val started = SystemClock.elapsedRealtime()
            val period = Store.state.value.interval * 60_000L
            // Renewed every round so that it can never outlive a hung service.
            wakeLock?.acquire(period + 5 * 60_000L)
            shareOnce()
            scope.launch { PartnerWidget.update(applicationContext) }
            Chat.check()
            while (true) {
                val left = started + period - SystemClock.elapsedRealtime()
                if (left <= 0) break
                // During a conversation the server is asked to answer as soon as a message arrives.
                if (Chat.live && left > 30_000 && Chat.check(wait = 25)) continue
                delay(minOf(left, if (Chat.live) 5_000L else 30_000L))
            }
        }
    }

    private suspend fun shareOnce() {
        val s = Store.state.value
        val pairing = s.pairing ?: return
        try {
            val fix = currentLocation() ?: throw IOException("No location found. Is location switched on?")
            val position = Position(
                s.name, fix.latitude, fix.longitude, fix.accuracy.toDouble(), fix.time / 1000, s.interval,
            )
            for (attempt in 1..3) {
                try {
                    Api.send(pairing, position)
                    break
                } catch (e: IOException) {
                    if (attempt == 3) throw e
                    delay(15_000)
                }
            }
            Log.i(TAG, "Position sent")
            Store.update { it.copy(lastSent = System.currentTimeMillis() / 1000, sendProblem = null) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Send failed: ${e.javaClass.simpleName}")
            Store.update { it.copy(sendProblem = e.message ?: "Could not send the position") }
        }
    }

    @SuppressLint("MissingPermission")
    private suspend fun currentLocation(): Location? {
        if (!hasLocationPermission(this)) throw IOException("Location permission is missing")
        val request = CurrentLocationRequest.Builder()
            .setPriority(Priority.PRIORITY_HIGH_ACCURACY)
            .setMaxUpdateAgeMillis(5_000)
            .setDurationMillis(40_000)
            .build()
        return suspendCancellableCoroutine { cont ->
            val cancel = CancellationTokenSource()
            LocationServices.getFusedLocationProviderClient(this)
                .getCurrentLocation(request, cancel.token)
                .addOnCompleteListener { if (cont.isActive) cont.resume(if (it.isSuccessful) it.result else null) }
            cont.invokeOnCancellation { cancel.cancel() }
        }
    }

    private fun notification() = NotificationCompat.Builder(this, CHANNEL)
        .setSmallIcon(R.drawable.ic_notification)
        .setContentTitle("Sharing your location")
        .setContentText("Every ${Store.state.value.interval} minutes")
        .setOngoing(true)
        .setSilent(true)
        .setContentIntent(
            PendingIntent.getActivity(
                this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE,
            ),
        )
        .build()

    override fun onCreate() {
        super.onCreate()
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, "Location sharing", NotificationManager.IMPORTANCE_LOW),
        )
    }

    override fun onDestroy() {
        running = false
        scope.cancel()
        wakeLock?.let { if (it.isHeld) it.release() }
        super.onDestroy()
    }

    companion object {
        private const val TAG = "TwoPin"
        private const val CHANNEL = "sharing"

        /** True while the send loop is alive in this process. */
        @Volatile var running = false
            private set

        fun start(context: Context) =
            ContextCompat.startForegroundService(context, Intent(context, LocationService::class.java))

        fun stop(context: Context) {
            context.stopService(Intent(context, LocationService::class.java))
        }

        fun hasLocationPermission(context: Context) = ContextCompat.checkSelfPermission(
            context, Manifest.permission.ACCESS_FINE_LOCATION,
        ) == PackageManager.PERMISSION_GRANTED
    }
}

/** Resumes sharing after a reboot or an app update. */
class RestartReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        Store.init(context)
        val s = Store.state.value
        if (s.pairing != null) MailJob.schedule(context)
        if (s.sharing && s.pairing != null) {
            runCatching { LocationService.start(context) }
        }
    }
}
