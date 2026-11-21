package com.misskim.wakeword

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * 부팅 후 자동 시작: Android 15+는 BOOT_COMPLETED에서 마이크형 포그라운드 서비스를
 * 직접 시작할 수 없어서, 탭하면 MainActivity가 서비스를 켜는 알림을 띄운다 (REVIEW.md 반영).
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED &&
            intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        if (!Prefs.bootNotify(ctx)) return
        Launcher.ensureChannels(ctx)
        val open = Intent(ctx, MainActivity::class.java).apply {
            putExtra(MainActivity.EXTRA_AUTOSTART, true)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        val pi = PendingIntent.getActivity(
            ctx, 0, open,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val noti = Notification.Builder(ctx, Launcher.CHANNEL_ALERT)
            .setSmallIcon(R.drawable.ic_mic)
            .setContentTitle("미스킴 호출어")
            .setContentText("탭하면 호출어 감지를 시작해요")
            .setContentIntent(pi)
            .setAutoCancel(true)
            .build()
        ctx.getSystemService(NotificationManager::class.java)?.notify(3004, noti)
        WakeLog.log(ctx, "부팅 감지 — 시작 알림 표시")
    }
}
