package com.misskim.wakeword

import android.content.Context
import org.json.JSONObject

/** 설정 저장 (앱 전용 SharedPreferences). */
object Prefs {
    private const val FILE = "wakeword_prefs"
    const val DEFAULT_TARGET_PACKAGE = "com.facebook.aura"

    private fun sp(ctx: Context) = ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    fun targetPackage(ctx: Context): String =
        sp(ctx).getString("target_package", DEFAULT_TARGET_PACKAGE) ?: DEFAULT_TARGET_PACKAGE
    fun setTargetPackage(ctx: Context, v: String) =
        sp(ctx).edit().putString("target_package", v.trim()).apply()

    fun bootNotify(ctx: Context): Boolean = sp(ctx).getBoolean("boot_notify", true)
    fun setBootNotify(ctx: Context, v: Boolean) =
        sp(ctx).edit().putBoolean("boot_notify", v).apply()

    fun vibrateOnDetect(ctx: Context): Boolean = sp(ctx).getBoolean("vibrate", true)
    fun setVibrateOnDetect(ctx: Context, v: Boolean) =
        sp(ctx).edit().putBoolean("vibrate", v).apply()

    fun beepOnDetect(ctx: Context): Boolean = sp(ctx).getBoolean("beep", true)
    fun setBeepOnDetect(ctx: Context, v: Boolean) =
        sp(ctx).edit().putBoolean("beep", v).apply()

    /** 단어별 인식 신뢰도 임계값 (0.0이면 끔). Vosk 문법 모드엔 감도가 없어 이걸로 대신한다. 기본 0.6 (v0.2.2~). */
    fun threshold(ctx: Context): Float = sp(ctx).getFloat("threshold", 0.6f)
    fun setThreshold(ctx: Context, v: Float) =
        sp(ctx).edit().putFloat("threshold", v).apply()

    /** v0.2.2 1회 마이그레이션: 기본값이던 0.0(끔)이 저장돼 있으면 0.6으로 올린다. 사용자가 직접 0으로 둔 경우와 구분할 수 없어 1회만 적용. */
    fun ensureThresholdMigrated(ctx: Context) {
        val s = sp(ctx)
        if (s.getBoolean("threshold_migrated_022", false)) return
        val e = s.edit().putBoolean("threshold_migrated_022", true)
        if (s.getFloat("threshold", 0.6f) == 0.0f) e.putFloat("threshold", 0.6f)
        e.apply()
    }

    fun cooldownSec(ctx: Context): Int = sp(ctx).getInt("cooldown_sec", 3)
    fun setCooldownSec(ctx: Context, v: Int) =
        sp(ctx).edit().putInt("cooldown_sec", v).apply()

    // ── 통화 자동 연결 (v0.3.0, 접근성 서비스 연동) ──

    /** 감지 후 대상 앱의 통화 버튼까지 자동으로 누를지. */
    fun autoCall(ctx: Context): Boolean = sp(ctx).getBoolean("auto_call", true)
    fun setAutoCall(ctx: Context, v: Boolean) =
        sp(ctx).edit().putBoolean("auto_call", v).apply()

    /** 자동 클릭 무장 만료 시각(ms). 감지 시점에 now+30초로 걸고, 클릭 성공/만료 시 0. */
    fun armedUntil(ctx: Context): Long = sp(ctx).getLong("auto_call_armed_until", 0L)
    fun setArmedUntil(ctx: Context, v: Long) =
        sp(ctx).edit().putLong("auto_call_armed_until", v).apply()

    /** 통화 버튼을 눌러 통화 화면으로 넘어간 상태인지 — 대상 앱 이탈 시 감지 재개 판단에 쓴다. */
    fun callActive(ctx: Context): Boolean = sp(ctx).getBoolean("call_active", false)
    fun setCallActive(ctx: Context, v: Boolean) =
        sp(ctx).edit().putBoolean("call_active", v).apply()

    /** 통화 버튼을 클릭한 시각(ms) — 클릭 직후 화면 전환을 통화 종료로 오판하지 않기 위한 유예 기준. */
    fun callClickedAt(ctx: Context): Long = sp(ctx).getLong("call_clicked_at", 0L)
    fun setCallClickedAt(ctx: Context, v: Long) =
        sp(ctx).edit().putLong("call_clicked_at", v).apply()

    // ── 설정 백업/복원 (v0.3.2) — 폰 교체 대비. 값 설정만 옮긴다 (권한·접근성 같은 시스템 설정은 옮길 수 없어 체크리스트로 안내).

    private val RUNTIME_KEYS = setOf("auto_call_armed_until", "call_active", "call_clicked_at")

    fun exportJson(ctx: Context): String {
        val all = sp(ctx).all
        val obj = JSONObject()
        for ((k, v) in all) {
            if (k in RUNTIME_KEYS) continue
            obj.put(k, v)
        }
        return obj.toString()
    }

    /** 성공하면 true. 형식이 다르면 아무것도 바꾸지 않고 false. */
    fun importJson(ctx: Context, json: String): Boolean {
        return try {
            val obj = JSONObject(json)
            val e = sp(ctx).edit()
            val keys = obj.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                if (k in RUNTIME_KEYS) continue
                when (val v = obj.get(k)) {
                    is Boolean -> e.putBoolean(k, v)
                    is Int -> e.putInt(k, v)
                    is Long -> e.putLong(k, v)
                    is Double -> e.putFloat(k, v.toFloat())
                    is String -> e.putString(k, v)
                }
            }
            e.apply()
            true
        } catch (_: Exception) { false }
    }
}
