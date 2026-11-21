package com.misskim.wakeword

import android.app.Activity
import android.app.KeyguardManager
import android.os.Bundle

/** 전체화면 알림으로 뜨면 화면을 켜고 잠금 해제를 요청한 뒤 대상 앱을 실행하고 종료한다. */
class LaunchTrampolineActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setShowWhenLocked(true)
        setTurnScreenOn(true)
        val km = getSystemService(KeyguardManager::class.java)
        if (km != null && km.isKeyguardLocked) {
            km.requestDismissKeyguard(this, object : KeyguardManager.KeyguardDismissCallback() {
                override fun onDismissSucceeded() = launchAndFinish()
                override fun onDismissError() = launchAndFinish()
                override fun onDismissCancelled() = launchAndFinish()
            })
        } else {
            launchAndFinish()
        }
    }

    private fun launchAndFinish() {
        val pkg = Prefs.targetPackage(this)
        val intent = Launcher.launchIntent(this, pkg)
        if (intent != null) {
            try {
                startActivity(intent)
                WakeLog.log(this, "트램펄린에서 대상 앱 실행 ($pkg)")
            } catch (e: Exception) {
                WakeLog.log(this, "트램펄린 실행 실패: ${e.javaClass.simpleName}")
            }
        } else {
            WakeLog.log(this, "트램펄린: 대상 앱을 찾을 수 없음 ($pkg)")
        }
        finish()
    }
}
