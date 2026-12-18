package com.diman4ig0.isaaclauncher

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageInstaller
import android.os.Build
import java.io.File

class AppInstaller(private val context: Context) {
    companion object {
        const val ACTION_STATUS = "com.diman4ig0.isaaclauncher.INSTALL_STATUS"
        private var listener: ((Boolean, String) -> Unit)? = null
    }

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context?, intent: Intent?) {
            if (intent == null) return
            val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
            val msg = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE) ?: ""
            val ok = status == PackageInstaller.STATUS_SUCCESS
            listener?.invoke(ok, if (ok) "Установлено" else "Ошибка установки ($status): $msg")
        }
    }

    fun register(cb: (Boolean, String) -> Unit) {
        listener = cb
        val filter = IntentFilter(ACTION_STATUS)
        if (Build.VERSION.SDK_INT >= 33) {
            context.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            context.registerReceiver(receiver, filter)
        }
    }

    fun unregister() {
        listener = null
        try {
            context.unregisterReceiver(receiver)
        } catch (_: Throwable) {
        }
    }

    fun canInstall(): Boolean = context.packageManager.canRequestPackageInstalls()

    fun install(apk: File) {
        val pi = context.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setSize(apk.length())
            if (Build.VERSION.SDK_INT >= 31) {
                setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
            }
        }
        val id = pi.createSession(params)
        pi.openSession(id).use { session ->
            apk.inputStream().use { ins ->
                session.openWrite("base.apk", 0, apk.length()).use { os ->
                    ins.copyTo(os, 1 shl 20)
                    session.fsync(os)
                }
            }
            val intent = Intent(ACTION_STATUS).setPackage(context.packageName)
            var flags = PendingIntent.FLAG_UPDATE_CURRENT
            if (Build.VERSION.SDK_INT >= 31) flags = flags or PendingIntent.FLAG_MUTABLE
            val pending = PendingIntent.getBroadcast(context, 0, intent, flags)
            session.commit(pending.intentSender)
        }
    }
}
