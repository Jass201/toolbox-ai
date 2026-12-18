package com.jass.ferry

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener

class FerryApp : Application() {
    lateinit var store: Store; private set
    lateinit var relay: Relay; private set
    lateinit var connection: Connection; private set
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val claimed = HashSet<String>()

    override fun onCreate() {
        super.onCreate()
        store = Store(this)
        relay = Relay { store.pairing.value }
        connection = Connection(this)
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(Transfers.CH_TRANSFERS, "Transfers in progress", NotificationManager.IMPORTANCE_LOW))
        nm.createNotificationChannel(NotificationChannel(Transfers.CH_RECEIVED, "Received files", NotificationManager.IMPORTANCE_DEFAULT))
        nm.createNotificationChannel(NotificationChannel(Transfers.CH_CONNECTION, "Instant receive", NotificationManager.IMPORTANCE_MIN))
        if (store.pairing.value != null) { Transfers.schedulePeriodicCheck(this); ConnectionService.sync(this) }
    }

    /** Prevents the same transfer being downloaded twice by parallel triggers. */
    @Synchronized fun claim(id: String) = claimed.add(id)
    @Synchronized fun release(id: String) { claimed.remove(id) }

    fun onPaired(p: Pairing) {
        store.savePairing(p)
        Transfers.schedulePeriodicCheck(this)
        ConnectionService.sync(this)
        connection.restart()
        Transfers.receiveNow(this)
    }

    fun onUnpaired() {
        store.savePairing(null)
        connection.stopAll()
        ConnectionService.sync(this)
    }
}

/** Live WebSocket to the relay while the app is open or instant receive is on. Reconnects with backoff. */
class Connection(private val app: FerryApp) {
    private val _online = MutableStateFlow(false); val online: StateFlow<Boolean> = _online
    private val _devices = MutableStateFlow<List<DeviceInfo>>(emptyList()); val devices: StateFlow<List<DeviceInfo>> = _devices
    private val _me = MutableStateFlow(""); val me: StateFlow<String> = _me
    private var ws: WebSocket? = null
    private var users = 0
    private var attempt = 0
    private val handler = Handler(Looper.getMainLooper())

    @Synchronized fun acquire() { users++; if (ws == null) open() }
    @Synchronized fun release() { users = (users - 1).coerceAtLeast(0); if (users == 0) close() }
    @Synchronized fun restart() { close(); if (users > 0) open() }
    @Synchronized fun stopAll() { close(); _devices.value = emptyList() }

    private fun open() {
        if (app.store.pairing.value == null) return
        ws = runCatching { app.relay.socket(listener) }.getOrNull()
    }
    private fun close() { ws?.close(1000, null); ws = null; _online.value = false; handler.removeCallbacksAndMessages(null) }

    fun refreshDevices() = app.scope.launch {
        runCatching { app.relay.devices() }.onSuccess { (me, list) -> _me.value = me; _devices.value = list }
            .onFailure { if ((it as? RelayException)?.status == 401) app.onUnpaired() }
    }

    private val listener = object : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) { attempt = 0; _online.value = true; refreshDevices() }
        override fun onMessage(webSocket: WebSocket, text: String) {
            val type = runCatching { json.decodeFromString<JsonObject>(text)["type"]?.jsonPrimitive?.content }.getOrNull()
            when (type) {
                "transfer" -> Transfers.receiveNow(app)
                "hello" -> { refreshDevices(); Transfers.receiveNow(app) }
                "devices" -> refreshDevices()
            }
        }
        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) = dropped(webSocket, code)
        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) = dropped(webSocket, response?.code ?: 0)
    }

    private fun dropped(socket: WebSocket, code: Int) {
        synchronized(this) {
            if (socket != ws) return
            ws = null; _online.value = false
            if (code == 401 || code == 4001) { app.scope.launch(Dispatchers.Main) { app.onUnpaired() }; return }
            if (users == 0) return
            val delay = minOf(30_000L, 1000L shl minOf(attempt++, 5))
            handler.postDelayed({ synchronized(this) { if (ws == null && users > 0) open() } }, delay)
        }
    }
}

/** Optional foreground service that keeps the connection open so files arrive instantly. */
class ConnectionService : android.app.Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val n = NotificationCompat.Builder(this, Transfers.CH_CONNECTION).setSmallIcon(R.drawable.ic_notification)
            .setContentTitle("Ready to receive").setContentText("Files from your PC arrive instantly. Turn off in Ferry settings.")
            .setOngoing(true).setSilent(true).setPriority(NotificationCompat.PRIORITY_MIN)
            .setContentIntent(android.app.PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), android.app.PendingIntent.FLAG_IMMUTABLE)).build()
        try {
            ServiceCompat.startForeground(this, 2001, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } catch (e: Exception) { stopSelf(); return START_NOT_STICKY }
        if (!running) { running = true; (application as FerryApp).connection.acquire() }
        return START_STICKY
    }

    override fun onDestroy() {
        if (running) { running = false; (application as FerryApp).connection.release() }
        super.onDestroy()
    }

    companion object {
        @Volatile private var running = false
        fun sync(ctx: Context) {
            val app = ctx.applicationContext as FerryApp
            val want = app.store.instantReceive && app.store.pairing.value != null
            val i = Intent(ctx, ConnectionService::class.java)
            if (want) runCatching { ContextCompat.startForegroundService(ctx, i) } else ctx.stopService(i)
        }
    }
}

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) { ConnectionService.sync(context) }
}
