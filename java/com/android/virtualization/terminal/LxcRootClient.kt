package com.android.virtualization.terminal

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import com.topjohnwu.superuser.ipc.RootService
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

object LxcRootClient {
    private const val TAG = "LxcRootClient"

    @Volatile private var service: ILxcRootService? = null
    @Volatile private var pendingLatch: CountDownLatch? = null

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            service = ILxcRootService.Stub.asInterface(binder)
            Log.i(TAG, "LxcRootService connected")
            pendingLatch?.countDown()
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            service = null
            Log.w(TAG, "LxcRootService disconnected")
        }
    }

    fun cached(): ILxcRootService? = service

    fun getService(context: Context, timeoutSec: Long = 30): ILxcRootService {
        service?.let { return it }
        synchronized(this) {
            service?.let { return it }
            val latch = CountDownLatch(1)
            pendingLatch = latch
            val appCtx = context.applicationContext
            Handler(Looper.getMainLooper()).post {
                RootService.bind(Intent(appCtx, LxcRootService::class.java), connection)
            }
            latch.await(timeoutSec, TimeUnit.SECONDS)
            pendingLatch = null
            return service ?: throw IllegalStateException("Root access denied or timed out")
        }
    }
}
