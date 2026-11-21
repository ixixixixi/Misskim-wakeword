package com.misskim.wakeword

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.provider.Settings

/**
 * 대상 앱 실행 사다리 (GatePass 방식 재사용):
 * 1) SYSTEM_ALERT_WINDOW 권한이 있으면 서비스에서 직접 startActivity (BAL 예외)
 * 2) full-screen intent 알림 → 트램펄린 액티비티가 화면을 켜고 실행
 * 3) 탭하면 열리는 고우선순위 알림
 * 어떤 경로를 썼는지 로그에 남긴다.
 */
object Launcher {
    const val CHANNEL_LISTEN = "wakeword_listen"
    const val CHANNEL_ALERT = "wakeword_alert"
    private const val NOTI_FSI = 3001
    private const val NOTI_TAP = 3002
    private const val NOTI_PROBLEM = 3003

    fun ensureChannels(ctx: Context) {
        val nm = ctx.getSystemService(NotificationManager::class.java) ?: return
        if (nm.getNotificationChannel(CHANNEL_LISTEN) == null) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_LISTEN, "호출어 감지 상태", NotificationManager.IMPORTANCE_LOW)
            )
        }
        if (nm.getNotificationChannel(CHANNEL_ALERT) == null) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_ALERT, "호출어 감지 알림", NotificationManager.IMPORTANCE_HIGH)
            )
        }
    }

    fun launchIntent(ctx: Context, pkg: String): Intent? =
        ctx.packageManager.getLaunchIntentForPackage(pkg)?.apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }

    /** 실행을 시도하고 사용한 경로 이름을 돌려준다. */
    fun launch(ctx: Context, reason: String): String {
        ensureChannels(ctx)
        val pkg = Prefs.targetPackage(ctx)
        val intent = launchIntent(ctx, pkg)
        if (intent == null) {
            WakeLog.log(ctx, "실행 실패 ($reason): 대상 앱을 찾을 수 없음 ($pkg)")
            notifyProblem(ctx, "대상 앱($pkg)이 설치돼 있지 않거나 패키지명이 달라요")
            return "not-installed"
        }
        // 1) 다른 앱 위에 표시 권한이 있으면 백그라운드 실행이 허용된다
        if (Settings.canDrawOverlays(ctx)) {
            try {
                ctx.startActivity(intent)
                WakeLog.log(ctx, "대상 앱 실행 ($reason, 경로: 직접 실행)")
                return "direct"
            } catch (e: Exception) {
                WakeLog.log(ctx, "직접 실행 실패 ($reason): ${e.javaClass.simpleName} — 다음 경로로")
            }
        }
        // 2) full-screen intent → 트램펄린 (canUseFullScreenIntent는 API 34+ 메서드라 가드 필요 — v0.2.3)
        val nm = ctx.getSystemService(NotificationManager::class.java)
        if (nm != null && (android.os.Build.VERSION.SDK_INT < 34 || nm.canUseFullScreenIntent())) {
            val trampoline = Intent(ctx, LaunchTrampolineActivity::class.java)
            val pi = PendingIntent.getActivity(
                ctx, 0, trampoline,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val noti = Notification.Builder(ctx, CHANNEL_ALERT)
                .setSmallIcon(R.drawable.ic_mic)
                .setContentTitle("미스킴 호출 감지")
                .setContentText("대상 앱을 여는 중")
                .setCategory(Notification.CATEGORY_CALL)
                .setFullScreenIntent(pi, true)
                .setContentIntent(pi)
                .setAutoCancel(true)
                .build()
            nm.notify(NOTI_FSI, noti)
            WakeLog.log(ctx, "대상 앱 실행 ($reason, 경로: 전체화면 알림→트램펄린)")
            return "fullscreen"
        }
        // 3) 탭 알림
        if (nm != null) {
            val pi = PendingIntent.getActivity(
                ctx, 0, intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val noti = Notification.Builder(ctx, CHANNEL_ALERT)
                .setSmallIcon(R.drawable.ic_mic)
                .setContentTitle("미스킴 호출 감지")
                .setContentText("눌러서 대상 앱을 여세요")
                .setContentIntent(pi)
                .setAutoCancel(true)
                .build()
            nm.notify(NOTI_TAP, noti)
        }
        WakeLog.log(ctx, "대상 앱 실행 ($reason, 경로: 탭 알림)")
        return "tap-notification"
    }

    fun notifyProblem(ctx: Context, text: String) {
        ensureChannels(ctx)
        val nm = ctx.getSystemService(NotificationManager::class.java) ?: return
        val pi = PendingIntent.getActivity(
            ctx, 0, Intent(ctx, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val noti = Notification.Builder(ctx, CHANNEL_ALERT)
            .setSmallIcon(R.drawable.ic_mic)
            .setContentTitle("미스킴 호출어 확인 필요")
            .setContentText(text)
            .setContentIntent(pi)
            .setAutoCancel(true)
            .build()
        nm.notify(NOTI_PROBLEM, noti)
    }
}
