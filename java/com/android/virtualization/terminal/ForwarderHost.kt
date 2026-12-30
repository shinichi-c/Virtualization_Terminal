package com.android.virtualization.terminal

import android.util.Log

object ForwarderHost {
    private const val TAG = "ForwarderHost"

    val isNativeAvailable: Boolean = try {
        System.loadLibrary("forwarder_host_jni")
        true
    } catch (e: UnsatisfiedLinkError) {
        Log.i(TAG, "libforwarder_host_jni not bundled; using LXC shared-netns mode")
        false
    }

    fun run(cid: Int, callback: ForwardingCallback?) {
        if (isNativeAvailable) nativeRun(cid, callback)
    }

    fun shutdown() {
        if (isNativeAvailable) nativeShutdown()
    }

    fun updateListeningPorts(ports: IntArray?) {
        if (isNativeAvailable) nativeUpdateListeningPorts(ports)
    }

    @JvmStatic private external fun nativeRun(cid: Int, callback: ForwardingCallback?)
    @JvmStatic private external fun nativeShutdown()
    @JvmStatic private external fun nativeUpdateListeningPorts(ports: IntArray?)

    interface ForwardingCallback {
        fun onForwardingRequestReceived(guestTcpPort: Int, vsockPort: Int)
    }
}
