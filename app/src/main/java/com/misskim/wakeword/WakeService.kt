package com.misskim.wakeword

import android.Manifest
import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Build
import android.os.IBinder
import android.os.VibrationEffect
import android.os.VibratorManager
import org.json.JSONObject
import org.vosk.Model
import org.vosk.Recognizer
import org.vosk.android.RecognitionListener
import org.vosk.android.SpeechService
import kotlin.concurrent.thread

/**
 * 호출어 상시 감지 포그라운드 서비스 (마이크 타입).
 * 엔진: Vosk 오프라인 STT를 문법 ["헤이 뮤즈", "미스 킴", "[unk]"]로 제한한 키워드 스포팅.
 * 모델 복사·로드는 시간이 걸리므로 워커 스레드에서 하고, 시작/중지는 동기화로 직렬화한다.
 * 인식 콜백은 SpeechService가 메인 스레드로 전달한다.
 */
class WakeService : Service(), RecognitionListener {

    companion object {
        const val ACTION_STOP = "com.misskim.wakeword.STOP"
        const val ACTION_RELOAD = "com.misskim.wakeword.RELOAD"
        const val ACTION_RESUME_AFTER_CALL = "com.misskim.wakeword.RESUME_AFTER_CALL"
        const val WAKE_PHRASE = "헤이뮤즈"
        // 호출어 목록 (공백 제거 기준). 첫 번째가 대표 호출어, 나머지는 보조 호출어.
        // (2026-11-21 사용자 확정: 열리는 건 "헤이 뮤즈"와 "헤이 미스킴" 둘만. "미스킴" 단독은 안 열리게.)
        val WAKE_PHRASES = listOf("헤이뮤즈", "헤이미스킴")
        // 호출어를 단어 단위로 나눈 목록 (WAKE_PHRASES와 같은 순서) — 구간 검증용.
        val WAKE_PHRASE_WORDS = listOf(listOf("헤이", "뮤즈"), listOf("헤이", "미스", "킴"))
        // 주의: 모델 어휘에 "헤이뮤즈"/"미스킴"이라는 단어는 없고 "헤이"/"뮤즈", "미스"/"킴"이 따로 있다.
        // 문법에 붙여 쓰면 Vosk가 경고를 남기고 조용히 버려서(0 arcs) 영원히 감지가 안 된다
        // — 2026-11-20 PC vosk로 실측 확인 ("헤이 뮤즈" 5 arcs, "헤이뮤즈" 0 arcs). 띄어 써야 한다.
        // 미끼(filler) 문법 (v0.2.3): 다른 비서 호출어·유사 발음을 경쟁 구로 넣어두면, 그 소리가 호출어로
        // 억지 매칭되지 않고 미끼 구로 빠져 그대로 탈락한다. PC 실측(TTS): 미끼 없이는 "헤이 빅스비"가
        // '헤이 미스 킴'으로 변환됐고, 미끼를 넣으니 '헤이 빅스비'로 정확히 빠져 정작 "헤이 뮤즈"는 그대로 잡혔다.
        // 미끼 구는 matchSegmentPhrase에서 절대 매칭되지 않으므로 별도 처리가 필요 없다.
        const val GRAMMAR = "[\"헤이 뮤즈\", \"헤이 미스 킴\", \"미스 킴\", " +
            "\"헤이 빅스비\", \"헤이 구글\", \"오케이 구글\", \"헤이 시리\", \"헤이 뮤직\", \"헤이 문서\", \"미스 김\", " +
            "\"헤이 버스\", \"헤이 뉴스\", \"헤이 무스\", \"헤이 주스\", \"헤이 케이스\", \"해무\", \"헤이 뮤 킴\", " +
            "\"[unk]\"]"
        private const val SAMPLE_RATE = 16000f
        private const val NOTI_ID = 3000

        @Volatile var running: Boolean = false
        @Volatile var status: String = "중지됨"

        fun start(ctx: Context) {
            val i = Intent(ctx, WakeService::class.java)
            ctx.startForegroundService(i)
        }

        fun stop(ctx: Context) {
            val i = Intent(ctx, WakeService::class.java).setAction(ACTION_STOP)
            try { ctx.startService(i) } catch (_: Exception) { }
        }

        fun reload(ctx: Context) {
            val i = Intent(ctx, WakeService::class.java).setAction(ACTION_RELOAD)
            try { ctx.startService(i) } catch (_: Exception) { }
        }

        /** 통화 종료(대상 앱 이탈) 후 접근성 서비스가 감지 재개를 요청할 때. */
        fun resumeAfterCall(ctx: Context) {
            val i = Intent(ctx, WakeService::class.java).setAction(ACTION_RESUME_AFTER_CALL)
            try { ctx.startService(i) } catch (_: Exception) { }
        }
    }

    private var model: Model? = null
    private var recognizer: Recognizer? = null
    private var speechService: SpeechService? = null
    private var lastDetectMs: Long = 0
    /** 한 발화에서 한 번만 발화하기 위한 플래그 — 호출어가 없는 가설이 오면 다시 무장된다. */
    @Volatile private var utteranceArmed: Boolean = true
    /** 세션 가드 (v0.2.3): 엔진이 살아 있을 때만 콜백을 받는다. 중지·재시작 뒤에 도착한 이전 세션 결과는 무시. */
    @Volatile private var acceptingResults: Boolean = false
    /** 현재 구간에서 본 부분 결과의 최대 토큰 수 — 구간 종료 판정(부분 이력 게이트)에 쓴다. */
    @Volatile private var maxPartialTokens: Int = 0
    /** 연속 오류 횟수 — onError 백오프 재시작 상한용. 엔진 시작 성공 시 0으로. */
    @Volatile private var consecutiveErrors: Int = 0

    /** 단어 1개의 인식 정보. conf/start/end가 JSON에 없으면 -1. */
    private data class WordInfo(val word: String, val conf: Double, val start: Double, val end: Double)

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        Prefs.ensureThresholdMigrated(this)
        when (intent?.action) {
            ACTION_STOP -> {
                acceptingResults = false
                thread(name = "wake-engine-stop") { stopEngine() }
                running = false
                status = "중지됨"
                WakeLog.log(this, "서비스 중지")
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_RELOAD -> {
                // 설정값(임계값·쿨다운·대상 앱)은 판정 시점에 Prefs에서 바로 읽으므로 엔진 재시작이 필요 없다 (v0.2.3).
                // 엔진이 죽어 있을 때만 다시 띄운다. Model 재로드(수 초)도 이로써 사라진다.
                if (speechService != null) {
                    WakeLog.log(this, "설정 적용 — 엔진 유지 (값은 즉시 반영)")
                } else {
                    WakeLog.log(this, "설정 적용 — 엔진이 없어 재시작")
                    startEngineAsync()
                }
                return START_STICKY
            }
            ACTION_RESUME_AFTER_CALL -> {
                if (running && speechService == null) {
                    WakeLog.log(this, "통화 종료 — 감지 재개")
                    startEngineAsync()
                }
                return START_STICKY
            }
        }
        running = true
        status = "시작 중…"
        try {
            startForegroundWithStatus("호출어 감지를 시작하는 중")
        } catch (e: Exception) {
            // sticky 재시작 등 백그라운드에서 마이크 FGS 시작이 거부되면 크래시 루프 대신 탭 재개 알림으로 (v0.2.3)
            WakeLog.log(this, "포그라운드 시작 실패: ${e.javaClass.simpleName} — 탭 재개 알림으로 전환")
            running = false
            status = "시작 실패 — 알림을 눌러 재개하세요"
            Launcher.notifyProblem(this, "호출어 감지를 시작하지 못했어요 — 앱을 열어 다시 시작하세요")
            stopSelf()
            return START_NOT_STICKY
        }
        WakeLog.log(this, "서비스 시작")
        startEngineAsync()
        return START_STICKY
    }

    override fun onDestroy() {
        thread(name = "wake-engine-stop") { stopEngine() }
        running = false
        status = "중지됨"
        super.onDestroy()
    }

    private fun startForegroundWithStatus(text: String) {
        val noti = buildNotification(text)
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(NOTI_ID, noti, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
        } else {
            startForeground(NOTI_ID, noti)
        }
    }

    private fun updateStatus(text: String) {
        status = text
        try {
            val nm = getSystemService(android.app.NotificationManager::class.java)
            nm?.notify(NOTI_ID, buildNotification(text))
        } catch (_: Exception) { }
    }

    private fun buildNotification(text: String): Notification {
        Launcher.ensureChannels(this)
        val openPi = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stopPi = PendingIntent.getService(
            this, 1, Intent(this, WakeService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return Notification.Builder(this, Launcher.CHANNEL_LISTEN)
            .setSmallIcon(R.drawable.ic_mic)
            .setContentTitle("미스킴 호출어")
            .setContentText(text)
            .setContentIntent(openPi)
            .addAction(Notification.Action.Builder(null, "중지", stopPi).build())
            .setOngoing(true)
            .build()
    }

    private fun startEngineAsync() {
        thread(name = "wake-engine") { startEngine() }
    }

    @Synchronized
    private fun startEngine() {
        stopEngineLocked()
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            updateStatus("마이크 권한이 필요해요 — 앱을 열어 권한을 허용하세요")
            WakeLog.log(this, "엔진 시작 실패: 마이크 권한 없음")
            return
        }
        try {
            if (!ModelStore.isReady(this)) {
                updateStatus("모델 복사 중… (처음 한 번만, 약 250MB)")
            }
            val dir = ModelStore.ensureCopied(this)
            updateStatus("모델을 불러오는 중…")
            val m = Model(dir.absolutePath)
            val rec = Recognizer(m, SAMPLE_RATE, GRAMMAR)
            // 단어별 신뢰도(conf)를 결과 JSON에 넣어 임계값 판정에 쓴다
            rec.setWords(true)
            rec.setPartialWords(true)
            val svc = SpeechService(rec, SAMPLE_RATE)
            model = m
            recognizer = rec
            speechService = svc
            consecutiveErrors = 0
            acceptingResults = true
            svc.startListening(this)
            updateStatus("감지 중 — '$WAKE_PHRASE'이라고 말해 보세요")
            WakeLog.log(this, "Vosk 엔진 시작 완료 (모델 ${ModelStore.MODEL_ID})")
        } catch (e: Exception) {
            WakeLog.log(this, "엔진 시작 실패: ${e.javaClass.simpleName} ${e.message}")
            updateStatus("엔진 시작 실패: ${e.javaClass.simpleName} — 로그 확인")
            stopEngineLocked()
        }
    }

    private fun stopEngine() {
        synchronized(this) { stopEngineLocked() }
    }

    /** 호출자가 동기화(또는 엔진 스레드 단독 접근)를 보장할 때만 부른다. */
    private fun stopEngineLocked() {
        acceptingResults = false
        try { speechService?.stop() } catch (_: Exception) { }
        try { speechService?.shutdown() } catch (_: Exception) { }
        speechService = null
        try { recognizer?.close() } catch (_: Exception) { }
        recognizer = null
        try { model?.close() } catch (_: Exception) { }
        model = null
    }

    // ── RecognitionListener (SpeechService → 메인 스레드 콜백) ──

    override fun onPartialResult(hypothesis: String?) = checkHypothesis(hypothesis, segmentEnd = false)

    override fun onResult(hypothesis: String?) = checkHypothesis(hypothesis, segmentEnd = true)

    override fun onFinalResult(hypothesis: String?) = checkHypothesis(hypothesis, segmentEnd = true)

    override fun onError(e: Exception?) {
        WakeLog.log(this, "Vosk 오류: ${e?.javaClass?.simpleName} ${e?.message}")
        acceptingResults = false
        speechService = null
        // 죽은 채로 방치하지 않고 백오프 재시작 (v0.2.3). 연속 5회 실패하면 멈추고 사용자 재시작을 기다린다.
        if (running && consecutiveErrors < 5) {
            consecutiveErrors++
            updateStatus("감지 오류 — ${consecutiveErrors}번째 재시작 시도 중…")
            thread(name = "wake-engine-restart") {
                Thread.sleep(3000)
                if (running) startEngineAsync()
            }
        } else {
            updateStatus("감지 오류: ${e?.javaClass?.simpleName} — 앱에서 재시작해 보세요")
        }
    }

    override fun onTimeout() { }

    /**
     * 오인식 대책 (v0.2.2 + v0.2.3): 부분 결과로는 절대 실행하지 않고, 발화 구간이 끝났을 때만 판정한다.
     * 문법 제한 디코딩은 아무 말이나 문법 내 구로 억지 매칭하므로(PC 실측: "아 배고프다 밥 먹자" →
     * "미스 미스 킴", TV 뉴스 → 호출어 나열), 아래 게이트를 전부 통과한 구간만 실행한다.
     *  1) 구간 토큰이 호출어 정확히 1회와 완전히 일치 (v0.2.3: 반복 나열도 탈락 — Claude·Codex 검수 반영)
     *  2) 부분 이력 게이트: 구간 도중 부분 가설이 3토큰 이상으로 부풀었던 적이 있으면 탈락
     *     (final만 깔끔하게 접힌 긴 발화를 잡는다)
     *  3) 신뢰도: 임계값이 켜져 있으면 모든 단어에 conf가 있어야 하고 최소 conf가 임계값 이상
     *     (v0.2.3: conf 없는 단어를 1.0으로 치던 것 수정)
     *  4) 타이밍 게이트: 단어 길이·간격·구 전체 길이가 정상 발화 범위 안 (억지 매칭은 단어가 비정상적으로 늘어남)
     */
    private fun checkHypothesis(hypothesis: String?, segmentEnd: Boolean) {
        if (!acceptingResults) return
        if (hypothesis.isNullOrBlank()) return
        var text: String = hypothesis
        var words: List<WordInfo> = emptyList()
        try {
            val obj = JSONObject(hypothesis)
            text = if (obj.has("text")) obj.optString("text") else obj.optString("partial")
            val arr = obj.optJSONArray("result")
            if (arr != null) {
                words = (0 until arr.length()).map { i ->
                    val w = arr.getJSONObject(i)
                    WordInfo(
                        w.optString("word"),
                        w.optDouble("conf", -1.0),
                        w.optDouble("start", -1.0),
                        w.optDouble("end", -1.0)
                    )
                }
            }
        } catch (e: Exception) {
            // JSON이 아니면 원문을 그대로 텍스트로 취급한다
        }
        if (!segmentEnd) {
            // 부분 결과: 실행하지 않는다. 토큰 수 이력만 남기고, 호출어가 없는 가설이 오면 재무장한다.
            val partialTokens = text.split(" ").filter { it.isNotBlank() }.size
            if (partialTokens > maxPartialTokens) maxPartialTokens = partialTokens
            val normalized = text.replace(" ", "")
            if (WAKE_PHRASES.none { normalized.contains(it) }) utteranceArmed = true
            return
        }
        val partialMax = maxPartialTokens
        maxPartialTokens = 0
        // 구간 종료: 토큰 목록 (단어 정보가 없으면 텍스트를 띄어쓰기로 나눈다)
        val tokens = if (words.isNotEmpty()) words.map { it.word }
            else text.split(" ").filter { it.isNotBlank() }
        val matched = matchSegmentPhrase(tokens)
        if (matched == null) {
            val normalized = text.replace(" ", "")
            if (WAKE_PHRASES.any { normalized.contains(it) }) {
                WakeLog.log(this, "호출어 후보 무시 (구간 불일치): $text")
            }
            utteranceArmed = true
            return
        }
        if (!utteranceArmed) return
        // 게이트 2: 부분 이력 — final이 깔끔해도 도중에 그보다 훨씬 긴 가설이 있었다면 긴 발화가 접힌 것.
        // 기준은 매칭된 호출어 토큰 수 + 1 (3단어 호출어 "헤이 미스 킴"의 정상 부분 이력을 허용하기 위해 상대 기준).
        if (partialMax > tokens.size + 1) {
            WakeLog.log(this, "호출어 후보 무시 (부분 이력 ${partialMax}토큰): $text")
            utteranceArmed = true
            return
        }
        // 게이트 3: 신뢰도 — 켜져 있으면 conf가 실제로 있어야 한다
        val threshold = Prefs.threshold(this)
        val minConf = if (words.isNotEmpty() && words.all { it.conf >= 0 }) words.minOf { it.conf } else null
        if (threshold > 0f) {
            if (minConf == null) {
                WakeLog.log(this, "호출어 후보 무시 (신뢰도 정보 없음): $text")
                utteranceArmed = true
                return
            }
            if (minConf < threshold) {
                WakeLog.log(this, "호출어 인식했으나 신뢰도 부족으로 무시: conf=$minConf < $threshold ($text)")
                utteranceArmed = false
                return
            }
        }
        // 게이트 4: 타이밍 — 극단적인 이상만 거른다. 최소 길이 제한은 v0.2.6에서 걸었다가 사용자 실음성이
        // 더 빠르게 불려 전부 탈락하는 회귀가 생겨 v0.2.7에서 사실상 해제했다 (TTS 기준 캘리브레이션의 한계).
        // "헤뮤" 같은 압축 발화는 다시 통과할 수 있는 대신, 진짜 호출이 막히지 않는 쪽을 택했다.
        if (words.isNotEmpty() && words.all { it.start >= 0 && it.end >= it.start }) {
            val span = words.last().end - words.first().start
            val badDuration = words.any { (it.end - it.start) < 0.05 || (it.end - it.start) > 1.6 }
            val badGap = (1 until words.size).any { words[it].start - words[it - 1].end > 1.0 }
            if (span < 0.2 || span > 3.0 || badDuration || badGap) {
                WakeLog.log(this, "호출어 후보 무시 (타이밍 이상: span=${"%.2f".format(span)}s): $text")
                utteranceArmed = true
                return
            }
        }
        utteranceArmed = false
        WakeLog.log(this, "호출어 인식: $text" + (minConf?.let { " (conf=$it)" } ?: ""))
        onDetected()
    }

    /**
     * 구간 토큰이 호출어 정확히 1회와 완전히 일치하면 그 호출어를, 아니면 null을 돌려준다 (v0.2.3: 반복 허용 폐지).
     * 예: ["헤이","뮤즈"] → "헤이뮤즈" / ["헤이","뮤즈","헤이","뮤즈"] → null / ["미스","미스","킴"] → null
     */
    private fun matchSegmentPhrase(tokens: List<String>): String? {
        for (i in WAKE_PHRASES.indices) {
            if (tokens == WAKE_PHRASE_WORDS[i]) return WAKE_PHRASES[i]
        }
        return null
    }

    private fun onDetected() {
        val now = System.currentTimeMillis()
        val cooldownMs = Prefs.cooldownSec(this) * 1000L
        if (now - lastDetectMs < cooldownMs) return
        lastDetectMs = now
        WakeLog.log(this, "호출어 감지!")
        if (Prefs.vibrateOnDetect(this)) {
            try {
                val vm = getSystemService(VibratorManager::class.java)
                vm?.defaultVibrator?.vibrate(
                    VibrationEffect.createOneShot(200, VibrationEffect.DEFAULT_AMPLITUDE)
                )
            } catch (_: Exception) { }
        }
        if (Prefs.beepOnDetect(this)) {
            try {
                val tg = ToneGenerator(AudioManager.STREAM_NOTIFICATION, 80)
                tg.startTone(ToneGenerator.TONE_PROP_BEEP, 150)
                thread { Thread.sleep(300); try { tg.release() } catch (_: Exception) { } }
            } catch (_: Exception) { }
        }
        // 통화 자동 연결 (v0.3.0): 접근성이 켜져 있으면 무장 + 마이크 인계(엔진 정지) 후 앱 실행.
        // 엔진은 통화 종료(대상 앱 이탈) 때 접근성 서비스가 재개 요청하거나, 클릭 실패 시 워치독이 되살린다.
        if (Prefs.autoCall(this) && CallButtonService.isEnabled(this)) {
            Prefs.setArmedUntil(this, System.currentTimeMillis() + 30_000)
            WakeLog.log(this, "통화 자동 연결 무장 (30초) — 마이크 인계 위해 엔진 정지")
            thread(name = "wake-engine-handover") { stopEngine() }
            updateStatus("통화 연결 중 — 통화가 끝나면 다시 감지해요")
            thread(name = "wake-call-watchdog") {
                Thread.sleep(45_000)
                if (running && speechService == null && !Prefs.callActive(this@WakeService)) {
                    WakeLog.log(this@WakeService, "통화 연결이 안 된 것으로 보고 감지 재개 (워치독)")
                    Prefs.setArmedUntil(this@WakeService, 0L)
                    startEngineAsync()
                }
            }
        }
        Launcher.launch(this, "호출어 감지")
    }
}
