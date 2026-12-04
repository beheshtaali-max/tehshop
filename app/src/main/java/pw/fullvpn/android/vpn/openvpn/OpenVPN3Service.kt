package pw.fullvpn.android.vpn.openvpn

import android.content.Intent
import android.net.VpnService
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.util.Log
import com.example.fulluikotlin.infrastructure.vpn.traffic.VpnTrafficConstants
import java.net.InetAddress
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

class OpenVPN3Service : VpnService() {

    companion object {
        const val ACTION_START = "pw.fullvpn.android.OPENVPN3_START"
        const val ACTION_STOP = "pw.fullvpn.android.OPENVPN3_STOP"
        const val EXTRA_CONFIG = "config"
        const val EXTRA_USERNAME = "username"
        const val EXTRA_PASSWORD = "password"

        private const val TAG = "TEH-OpenVPN3"
        private const val NOTIFICATION_ID = 7310
    }

    private val nativeHandle = AtomicLong(0)
    private val nativeLock = Any()
    private val startGeneration = AtomicLong(0L)
    private val startRequested = AtomicBoolean(false)
    private var tun: ParcelFileDescriptor? = null
    private var builder: Builder? = null

    private var trafficStartedAt = 0L
    private var previousSampleAt = 0L
    private var previousDownload = 0L
    private var previousUpload = 0L
    private val handler = Handler(Looper.getMainLooper())

    private val trafficPoll = object : Runnable {
        override fun run() {
            val handle = nativeHandle.get()
            if (handle == 0L || trafficStartedAt == 0L) return

            try {
                val stats = synchronized(nativeLock) {
                    if (nativeHandle.get() != handle) return
                    OpenVPN3Native.nativeGetStats(handle)
                }
                if (stats.size >= 2) {
                    val now = SystemClock.elapsedRealtime()
                    val down = stats[0].coerceAtLeast(0L)
                    val up = stats[1].coerceAtLeast(0L)
                    val elapsed = (now - previousSampleAt).coerceAtLeast(1L)

                    val downSpeed =
                        if (previousSampleAt == 0L || down < previousDownload) 0L
                        else (down - previousDownload) * 1000L / elapsed

                    val upSpeed =
                        if (previousSampleAt == 0L || up < previousUpload) 0L
                        else (up - previousUpload) * 1000L / elapsed

                    previousSampleAt = now
                    previousDownload = down
                    previousUpload = up
                    sendTraffic(
                        VpnTrafficConstants.STATE_CONNECTED,
                        down, up, downSpeed, upSpeed
                    )
                }
            } catch (e: Exception) {
                Log.e(TAG, "OpenVPN traffic stats failed", e)
            }

            handler.postDelayed(this, 1000L)
        }
    }


    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                startGeneration.incrementAndGet()
                stopTunnel()
            }
            ACTION_START -> {
                val config = intent.getStringExtra(EXTRA_CONFIG).orEmpty()
                val username = intent.getStringExtra(EXTRA_USERNAME).orEmpty()
                val password = intent.getStringExtra(EXTRA_PASSWORD).orEmpty()

                if (config.isBlank()) {
                    onOpenVpnEvent("ERROR", "OpenVPN configuration is empty")
                    stopSelf()
                    return START_NOT_STICKY
                }

                if (!startRequested.compareAndSet(false, true)) {
                    Log.i(TAG, "OpenVPN start ignored: already starting or active")
                    return START_NOT_STICKY
                }

                val generation = startGeneration.incrementAndGet()

                startForeground(
                    NOTIFICATION_ID,
                    OpenVPN3Notification.create(this, "در حال اتصال به OpenVPN")
                )
                sendTraffic(VpnTrafficConstants.STATE_CONNECTING, 0L, 0L, 0L, 0L)

                Thread {
                    var handle = 0L
                    try {
                        handle = OpenVPN3Native.nativeCreate(this)

                        if (handle == 0L) {
                            synchronized(this@OpenVPN3Service) {
                                if (startGeneration.get() == generation) {
                                    onOpenVpnEvent("ERROR", "Native client creation failed")
                                    startRequested.set(false)
                                    stopSelf()
                                }
                            }
                            return@Thread
                        }

                        synchronized(this@OpenVPN3Service) {
                            if (startGeneration.get() != generation) {
                                synchronized(nativeLock) {
                                    OpenVPN3Native.nativeDestroy(handle)
                                }
                                return@synchronized
                            }

                            nativeHandle.set(handle)

                            val started = synchronized(nativeLock) {
                                OpenVPN3Native.nativeStart(
                                    handle, config, username, password
                                )
                            }

                            if (!started) {
                                onOpenVpnEvent("ERROR", "OpenVPN configuration rejected")
                                stopTunnel()
                            }
                        }
                    } catch (e: Exception) {
                        Log.e(TAG, "OpenVPN start failed", e)

                        synchronized(this@OpenVPN3Service) {
                            if (startGeneration.get() == generation) {
                                onOpenVpnEvent(
                                    "ERROR",
                                    e.message ?: "OpenVPN start failed"
                                )
                                stopTunnel()
                            } else if (handle != 0L && nativeHandle.get() != handle) {
                                runCatching {
                                    OpenVPN3Native.nativeDestroy(handle)
                                }
                            }
                        }
                    }
                }.start()
            }
        }
        return START_NOT_STICKY
    }

    fun protectSocket(fd: Int): Boolean = protect(fd)

    @Synchronized
    fun addTunAddress(
        address: String,
        prefix: Int,
        gateway: String,
        ipv6: Boolean,
        net30: Boolean
    ): Boolean {
        return try {
            ensureBuilder()
            builder?.addAddress(InetAddress.getByName(address), prefix)
            true
        } catch (e: Exception) {
            Log.e(TAG, "addTunAddress failed", e)
            false
        }
    }

    @Synchronized
    fun addTunRoute(address: String, prefix: Int, ipv6: Boolean): Boolean {
        return try {
            ensureBuilder()
            builder?.addRoute(InetAddress.getByName(address), prefix)
            true
        } catch (e: Exception) {
            Log.e(TAG, "addTunRoute failed", e)
            false
        }
    }

    @Synchronized
    fun addTunDns(address: String): Boolean {
        return try {
            ensureBuilder()
            builder?.addDnsServer(InetAddress.getByName(address))
            true
        } catch (e: Exception) {
            Log.e(TAG, "addTunDns failed", e)
            false
        }
    }

    @Synchronized
    fun setTunMtu(mtu: Int): Boolean {
        return try {
            ensureBuilder()
            builder?.setMtu(mtu)
            true
        } catch (e: Exception) {
            false
        }
    }

    @Synchronized
    fun setTunSessionName(name: String): Boolean {
        return try {
            ensureBuilder()
            builder?.setSession(name)
            true
        } catch (e: Exception) {
            false
        }
    }

    @Synchronized
    fun establishTun(): Int {
        return try {
            ensureBuilder()
            val descriptor = builder?.establish() ?: return -1
            tun?.close()
            tun = descriptor
            builder = null
            descriptor.detachFd()
        } catch (e: Exception) {
            Log.e(TAG, "TUN establish failed", e)
            -1
        }
    }

    @Synchronized
    private fun ensureBuilder() {
        if (builder == null) {
            builder = Builder()
                .setSession("TEH VPN - OpenVPN")
                .setMtu(1500)
        }
    }

    fun onOpenVpnEvent(name: String, info: String) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            handler.post { onOpenVpnEvent(name, info) }
            return
        }
        Log.i(TAG, "OpenVPN event: $name $info")
        when (name.uppercase()) {
            "CONNECTED" -> {
                startTrafficPolling()
                onOpenVpnEventBroadcast("CONNECTED", info)
            }
            "DISCONNECTED", "TUN_DOWN" -> {
                stopTrafficPolling(VpnTrafficConstants.STATE_DISCONNECTED)
                onOpenVpnEventBroadcast("DISCONNECTED", info)
                handler.post { stopTunnel() }
            }
            "ERROR", "FATAL_ERROR" -> {
                stopTrafficPolling(VpnTrafficConstants.STATE_ERROR)
                onOpenVpnEventBroadcast("ERROR", info)
                handler.post { stopTunnel() }
            }
            else -> {
                onOpenVpnEventBroadcast("CONNECTING", "$name $info")
            }
        }
    }


    private fun startTrafficPolling() {
        handler.removeCallbacks(trafficPoll)
        trafficStartedAt = SystemClock.elapsedRealtime()
        previousSampleAt = 0L
        previousDownload = 0L
        previousUpload = 0L
        handler.post(trafficPoll)
    }

    private fun stopTrafficPolling(finalState: String) {
        handler.removeCallbacks(trafficPoll)
        if (trafficStartedAt == 0L) return

        var down = previousDownload
        var up = previousUpload
        val handle = nativeHandle.get()

        if (handle != 0L) {
            runCatching {
                val stats = synchronized(nativeLock) {
                    if (nativeHandle.get() != handle) return@runCatching
                    OpenVPN3Native.nativeGetStats(handle)
                }
                if (stats.size >= 2) {
                    down = stats[0].coerceAtLeast(0L)
                    up = stats[1].coerceAtLeast(0L)
                }
            }
        }

        sendTraffic(finalState, down, up, 0L, 0L)
        previousDownload = down
        previousUpload = up
        trafficStartedAt = 0L
    }

    private fun sendTraffic(
        state: String,
        download: Long,
        upload: Long,
        downloadSpeed: Long,
        uploadSpeed: Long
    ) {
        val duration = if (trafficStartedAt > 0L) {
            ((SystemClock.elapsedRealtime() - trafficStartedAt) / 1000L)
                .coerceAtLeast(0L)
        } else 0L

        sendBroadcast(
            Intent(VpnTrafficConstants.ACTION_PROTOCOL_TRAFFIC)
                .setPackage(packageName)
                .putExtra(VpnTrafficConstants.EXTRA_PROTOCOL, VpnTrafficConstants.PROTOCOL_OPENVPN)
                .putExtra(VpnTrafficConstants.EXTRA_STATE, state)
                .putExtra(VpnTrafficConstants.EXTRA_DOWNLOAD_TOTAL, download)
                .putExtra(VpnTrafficConstants.EXTRA_UPLOAD_TOTAL, upload)
                .putExtra(VpnTrafficConstants.EXTRA_DOWNLOAD_SPEED, downloadSpeed)
                .putExtra(VpnTrafficConstants.EXTRA_UPLOAD_SPEED, uploadSpeed)
                .putExtra(VpnTrafficConstants.EXTRA_DURATION_SECONDS, duration)
                .putExtra(VpnTrafficConstants.EXTRA_TIMESTAMP, System.currentTimeMillis())
        )
    }

    private fun onOpenVpnEventBroadcast(state: String, info: String) {
        sendBroadcast(
            Intent("pw.fullvpn.android.OPENVPN3_EVENT")
                .setPackage(packageName)
                .putExtra("state", state)
                .putExtra("info", info)
        )
    }

    private fun stopTunnel() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            handler.post { stopTunnel() }
            return
        }

        stopTrafficPolling(VpnTrafficConstants.STATE_DISCONNECTED)

        synchronized(nativeLock) {
            val handle = nativeHandle.getAndSet(0)
            if (handle != 0L) {
                try {
                    OpenVPN3Native.nativeStop(handle)
                    OpenVPN3Native.nativeDestroy(handle)
                } catch (e: Exception) {
                    Log.e(TAG, "Native stop failed", e)
                }
            }
        }

        try {
            tun?.close()
        } catch (_: Exception) {
        }
        tun = null
        builder = null
        startRequested.set(false)

        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        startGeneration.incrementAndGet()
        stopTunnel()
        super.onDestroy()
    }
}
