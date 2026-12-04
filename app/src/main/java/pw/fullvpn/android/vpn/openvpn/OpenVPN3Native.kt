package pw.fullvpn.android.vpn.openvpn

import android.net.VpnService

object OpenVPN3Native {
    init {
        System.loadLibrary("openvpn3")
    }

    external fun nativeVersion(): String
    external fun nativeCreate(service: VpnService): Long
    external fun nativeStart(
        handle: Long,
        config: String,
        username: String,
        password: String
    ): Boolean
    external fun nativeGetStats(handle: Long): LongArray
    external fun nativeStop(handle: Long)
    external fun nativeDestroy(handle: Long)
}
