package io.github.koogcompose.device.location

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.location.LocationManager
import android.os.IBinder
import android.os.Looper
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.google.android.gms.location.LocationCallback
import com.google.android.gms.location.LocationRequest
import com.google.android.gms.location.LocationResult
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority
import java.io.File

/**
 * Records the device's position, also while the app is in the background. Recording runs in
 * [LocationTrackingService], which shows a notification for as long as it does.
 *
 * The app has to declare the service and its permissions:
 * ```xml
 * <uses-permission android:name="android.permission.ACCESS_FINE_LOCATION" />
 * <uses-permission android:name="android.permission.FOREGROUND_SERVICE" />
 * <uses-permission android:name="android.permission.FOREGROUND_SERVICE_LOCATION" />
 *
 * <service
 *     android:name="io.github.koogcompose.device.location.LocationTrackingService"
 *     android:exported="false"
 *     android:foregroundServiceType="location" />
 * ```
 *
 * Android only lets the service start while the app is visible.
 */
public class LocationTracker(context: Context) {
    private val appContext = context.applicationContext

    /**
     * Starts a new track, replacing the last one.
     *
     * @param intervalMs How often to record a position.
     * @return Null, or why tracking couldn't start, in words that can be shown to the user.
     */
    public fun start(intervalMs: Long): String? {
        if (!hasLocationPermission(appContext)) {
            return "Location permission is not granted. Allow location access and try again."
        }
        val locations = appContext.getSystemService(LocationManager::class.java)
        if (locations?.isLocationEnabled != true) {
            return "Location is turned off on this device. Turn it on and try again."
        }
        trackFile(appContext).delete()
        return try {
            ContextCompat.startForegroundService(
                appContext,
                Intent(appContext, LocationTrackingService::class.java)
                    .putExtra(EXTRA_INTERVAL_MS, intervalMs.coerceAtLeast(MIN_INTERVAL_MS)),
            )
            null
        } catch (e: IllegalStateException) {
            "Tracking can only be started while the app is open."
        } catch (e: SecurityException) {
            e.message ?: "The app isn't allowed to track the location."
        }
    }

    /** Stops recording and returns the complete track. */
    public fun stop(): List<TrackPoint> {
        appContext.stopService(Intent(appContext, LocationTrackingService::class.java))
        return track()
    }

    /** The points recorded so far. */
    public fun track(): List<TrackPoint> {
        val file = trackFile(appContext)
        return if (file.exists()) file.readLines().mapNotNull(TrackPoint::parse) else emptyList()
    }

    internal companion object {
        const val EXTRA_INTERVAL_MS = "interval_ms"
        const val MIN_INTERVAL_MS = 1_000L

        fun trackFile(context: Context): File = File(context.filesDir, "koog_track.csv")

        fun hasLocationPermission(context: Context): Boolean =
            listOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION).any {
                ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED
            }
    }
}

/** The foreground service behind [LocationTracker]. */
public class LocationTrackingService : Service() {
    private val client by lazy { LocationServices.getFusedLocationProviderClient(this) }

    private val callback = object : LocationCallback() {
        override fun onLocationResult(result: LocationResult) {
            val lines = result.locations.joinToString("") {
                TrackPoint(it.latitude, it.longitude, it.accuracy, it.time).toLine() + "\n"
            }
            LocationTracker.trackFile(this@LocationTrackingService).appendText(lines)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    @SuppressLint("MissingPermission")
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val preferences = getSharedPreferences("koog_tracker", Context.MODE_PRIVATE)
        // Without an intent, the system is restarting the service after it killed it.
        val interval = intent?.getLongExtra(LocationTracker.EXTRA_INTERVAL_MS, 0)?.takeIf { it > 0 }
            ?.also { preferences.edit().putLong(LocationTracker.EXTRA_INTERVAL_MS, it).apply() }
            ?: preferences.getLong(LocationTracker.EXTRA_INTERVAL_MS, 10_000)
        try {
            startForeground(NOTIFICATION_ID, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION)
            if (!LocationTracker.hasLocationPermission(this)) {
                stopSelf()
                return START_NOT_STICKY
            }
            client.removeLocationUpdates(callback)
            client.requestLocationUpdates(
                LocationRequest.Builder(Priority.PRIORITY_HIGH_ACCURACY, interval).build(),
                callback,
                Looper.getMainLooper(),
            )
        } catch (e: SecurityException) {
            // The permission was taken away.
            stopSelf()
            return START_NOT_STICKY
        }
        return START_STICKY
    }

    override fun onDestroy() {
        client.removeLocationUpdates(callback)
        super.onDestroy()
    }

    private fun notification(): Notification {
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "Location tracking", NotificationManager.IMPORTANCE_LOW)
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_mylocation)
            .setContentTitle("Recording your route")
            .setOngoing(true)
            .build()
    }

    private companion object {
        const val CHANNEL_ID = "koog_location"
        const val NOTIFICATION_ID = 0x4b00
    }
}
