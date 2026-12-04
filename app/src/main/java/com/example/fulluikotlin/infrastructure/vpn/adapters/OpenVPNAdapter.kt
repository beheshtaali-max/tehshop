package com.example.fulluikotlin.infrastructure.vpn.adapters

import android.annotation.SuppressLint
import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import com.example.fulluikotlin.data.local.datastore.SplitTunnelDataStore
import com.example.fulluikotlin.data.local.datastore.UserDataStore
import com.example.fulluikotlin.domain.model.ConnectionState
import com.example.fulluikotlin.domain.model.ProtocolType
import com.example.fulluikotlin.domain.model.Server
import pw.fullvpn.android.vpn.openvpn.OpenVPN3Service
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

class OpenVPNAdapter(
    appContext: Context,
    userDataStore: UserDataStore,
    splitTunnelDataStore: SplitTunnelDataStore
) : BaseVpnAdapter(appContext, userDataStore, splitTunnelDataStore) {

    private var activeServer: Server? = null
    private var receiver: BroadcastReceiver? = null

    @SuppressLint("UnspecifiedRegisterReceiverFlag")
    private fun registerReceiver() {
        if (receiver != null) return

        receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                when (intent.getStringExtra("state")) {
                    "CONNECTED" -> markConnected(activeServer)
                    "CONNECTING" -> markConnecting()
                    "DISCONNECTED" -> markDisconnected()
                    "ERROR" -> markError(
                        intent.getStringExtra("info") ?: "OpenVPN connection failed"
                    )
                }
            }
        }

        val filter = IntentFilter("pw.fullvpn.android.OPENVPN3_EVENT")
        if (Build.VERSION.SDK_INT >= 33) {
            appContext.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            appContext.registerReceiver(receiver, filter)
        }
    }

    override suspend fun connect(
        server: Server,
        protocol: ProtocolType,
        activity: Activity?
    ) {
        if (!prepareVpnPermission(activity)) return

        activeServer = server
        registerReceiver()
        markConnecting()

        try {
            val credentials = resolveCredentials(server)
            val config = decryptConfig(server)

            require(config.isNotBlank()) { "OpenVPN configuration is empty" }

            withContext(Dispatchers.IO) {
                val intent = Intent(appContext, OpenVPN3Service::class.java).apply {
                    action = OpenVPN3Service.ACTION_START
                    putExtra(OpenVPN3Service.EXTRA_CONFIG, config)
                    putExtra(OpenVPN3Service.EXTRA_USERNAME, credentials.first)
                    putExtra(OpenVPN3Service.EXTRA_PASSWORD, credentials.second)
                }

                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    appContext.startForegroundService(intent)
                } else {
                    appContext.startService(intent)
                }
            }
        } catch (e: Exception) {
            markError(e.message ?: "OpenVPN start failed", e)
        }
    }

    override suspend fun disconnect() {
        withContext(Dispatchers.IO) {
            val intent = Intent(appContext, OpenVPN3Service::class.java).apply {
                action = OpenVPN3Service.ACTION_STOP
            }
            runCatching { appContext.startService(intent) }
        }
        markDisconnected()
    }

    override fun release() {
        receiver?.let {
            runCatching { appContext.unregisterReceiver(it) }
        }
        receiver = null
        super.release()
    }
}
