package com.misskim.wakeword

import android.Manifest
import android.app.Activity
import android.app.NotificationManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast

/**
 * 설정 화면 (코드 UI — GatePass 패턴).
 * 엔진 상태(Vosk/모델)·대상 패키지·피드백·쿨다운·권한·진단.
 * v0.2.0부터 계정/키가 필요 없는 Vosk 오프라인 엔진이라 키 입력·파일 가져오기가 없다.
 */
class MainActivity : Activity() {

    companion object {
        const val EXTRA_AUTOSTART = "autostart"
        private const val REQ_PERM = 10
    }

    private lateinit var statusView: TextView
    private lateinit var pkgInput: EditText
    private lateinit var coolLabel: TextView
    private lateinit var thrLabel: TextView
    private lateinit var logView: TextView
    private var coolBar: SeekBar? = null
    private var thrBar: SeekBar? = null
    private var bootSwitch: Switch? = null
    private var vibSwitch: Switch? = null
    private var beepSwitch: Switch? = null
    private var autoCallSwitch: Switch? = null
    private var a11yStatusView: TextView? = null
    private var checklistView: TextView? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Prefs.ensureThresholdMigrated(this)
        buildUi()
        if (intent?.getBooleanExtra(EXTRA_AUTOSTART, false) == true) {
            tryAutoStart()
        }
    }

    override fun onResume() {
        super.onResume()
        refreshStatus()
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun buildUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(16), dp(16), dp(16))
        }
        fun label(text: String, bold: Boolean = false) = TextView(this).apply {
            this.text = text
            textSize = if (bold) 17f else 14f
            setPadding(0, dp(12), 0, dp(4))
            if (bold) setTypeface(typeface, android.graphics.Typeface.BOLD)
        }
        fun btn(text: String, onClick: () -> Unit) = Button(this).apply {
            this.text = text
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            )
            setOnClickListener { onClick() }
        }

        root.addView(label("미스킴 호출어", bold = true))
        statusView = TextView(this).apply { textSize = 14f }
        root.addView(statusView)

        root.addView(label("새 폰 설정 체크리스트", bold = true))
        root.addView(TextView(this).apply {
            textSize = 13f
            text = "폰을 바꾸면 앱 값은 아래 백업으로 옮기고, 시스템 설정은 이 목록의 ✗를 아래 버튼들로 하나씩 ✓로 만들면 끝이에요. (권한·접근성은 안드로이드 규칙상 자동 이전이 안 돼요)"
        })
        checklistView = TextView(this).apply { textSize = 13f }
        root.addView(checklistView)

        root.addView(btn("감지 시작") { saveSettings(); ensureMicThenStart() })
        root.addView(btn("감지 중지") { WakeService.stop(this); refreshStatus() })
        root.addView(btn("설정 저장 + 엔진 재시작") {
            saveSettings()
            if (WakeService.running) WakeService.reload(this)
            toast("저장했어요")
            refreshStatus()
        })

        root.addView(label("대상 앱 패키지명", bold = true))
        pkgInput = EditText(this).apply {
            setSingleLine(true)
            setText(Prefs.targetPackage(this@MainActivity))
        }
        root.addView(pkgInput)

        root.addView(label("옵션", bold = true))
        bootSwitch = Switch(this).apply {
            text = "부팅 후 시작 알림"
            isChecked = Prefs.bootNotify(this@MainActivity)
        }
        vibSwitch = Switch(this).apply {
            text = "감지 시 진동"
            isChecked = Prefs.vibrateOnDetect(this@MainActivity)
        }
        beepSwitch = Switch(this).apply {
            text = "감지 시 소리"
            isChecked = Prefs.beepOnDetect(this@MainActivity)
        }
        root.addView(bootSwitch); root.addView(vibSwitch); root.addView(beepSwitch)

        coolLabel = TextView(this)
        coolBar = SeekBar(this).apply {
            max = 10
            progress = Prefs.cooldownSec(this@MainActivity)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                    coolLabel.text = "재감지 쿨다운: ${p}초"
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        }
        coolLabel.text = "재감지 쿨다운: ${Prefs.cooldownSec(this)}초"
        root.addView(coolLabel)
        root.addView(coolBar)

        thrLabel = TextView(this)
        thrBar = SeekBar(this).apply {
            max = 90
            progress = (Prefs.threshold(this@MainActivity) * 100).toInt()
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                    thrLabel.text = thrText(p / 100.0)
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        }
        thrLabel.text = thrText(Prefs.threshold(this).toDouble())
        root.addView(thrLabel)
        root.addView(thrBar)

        root.addView(label("통화 자동 연결", bold = true))
        autoCallSwitch = Switch(this).apply {
            text = "감지하면 뮤즈 통화 버튼까지 자동 클릭"
            isChecked = Prefs.autoCall(this@MainActivity)
        }
        root.addView(autoCallSwitch)
        a11yStatusView = TextView(this).apply { textSize = 13f }
        root.addView(a11yStatusView)
        root.addView(btn("접근성 설정 열기 — '미스킴 호출어'를 켜주세요") {
            try {
                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            } catch (_: Exception) { toast("접근성 설정을 열 수 없어요") }
        })

        root.addView(label("권한", bold = true))
        root.addView(btn("마이크·알림 권한 요청") {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO, Manifest.permission.POST_NOTIFICATIONS), REQ_PERM)
        })
        root.addView(btn("다른 앱 위에 표시 허용 (직접 실행에 필요)") {
            try {
                startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
            } catch (_: Exception) { toast("설정 화면을 열 수 없어요") }
        })
        root.addView(btn("배터리 최적화 제외 요청") {
            try {
                startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName")))
            } catch (_: Exception) { toast("설정 화면을 열 수 없어요") }
        })
        if (Build.VERSION.SDK_INT >= 34) {
            root.addView(btn("전체화면 알림 허용 설정") {
                try {
                    startActivity(Intent(Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT, Uri.parse("package:$packageName")))
                } catch (_: Exception) { toast("설정 화면을 열 수 없어요") }
            })
        }

        root.addView(label("설정 백업 / 복원", bold = true))
        root.addView(btn("설정 백업 — 클립보드에 복사") {
            val cm = getSystemService(ClipboardManager::class.java)
            cm?.setPrimaryClip(ClipData.newPlainText("wakeword-settings", Prefs.exportJson(this)))
            toast("설정을 복사했어요 — 메모나 카톡 나에게 보내기에 붙여넣어 보관하세요")
        })
        root.addView(btn("설정 복원 — 클립보드에서 붙여넣기") {
            val cm = getSystemService(ClipboardManager::class.java)
            val clip = cm?.primaryClip?.getItemAt(0)?.coerceToText(this)?.toString()
            if (clip != null && Prefs.importJson(this, clip)) {
                toast("설정을 복원했어요 — 화면을 다시 엽니다")
                recreate()
            } else {
                toast("클립보드에 설정 백업이 없어요 — 먼저 백업을 복사해 주세요")
            }
        })

        root.addView(label("진단", bold = true))
        root.addView(btn("진단 기록 복사") { copyDiagnostics() })
        root.addView(btn("로그 지우기") {
            WakeLog.clear(this)
            toast("로그를 지웠어요")
            refreshStatus()
        })
        root.addView(btn("상태 새로고침") { refreshStatus() })
        logView = TextView(this).apply { textSize = 12f }
        root.addView(logView)

        setContentView(ScrollView(this).apply { addView(root) })
        refreshStatus()
    }

    private fun thrText(v: Double): String =
        if (v <= 0.0) "신뢰도 임계값: 끔 (인식되면 바로 실행)"
        else "신뢰도 임계값: ${"%.2f".format(v)} (단어 신뢰도가 이보다 낮으면 무시 — 오탐 줄이기)"

    private fun saveSettings() {
        Prefs.setTargetPackage(this, pkgInput.text.toString())
        coolBar?.let { Prefs.setCooldownSec(this, it.progress) }
        thrBar?.let { Prefs.setThreshold(this, it.progress / 100f) }
        bootSwitch?.let { Prefs.setBootNotify(this, it.isChecked) }
        vibSwitch?.let { Prefs.setVibrateOnDetect(this, it.isChecked) }
        beepSwitch?.let { Prefs.setBeepOnDetect(this, it.isChecked) }
        autoCallSwitch?.let { Prefs.setAutoCall(this, it.isChecked) }
    }

    private fun ensureMicThenStart() {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO, Manifest.permission.POST_NOTIFICATIONS), REQ_PERM)
            toast("마이크 권한을 허용한 뒤 다시 '감지 시작'을 누르세요")
            return
        }
        WakeService.start(this)
        refreshStatus()
    }

    private fun tryAutoStart() {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            WakeService.start(this)
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        refreshStatus()
    }

    private fun modelStatusText(): String {
        return if (ModelStore.isReady(this)) {
            "준비됨 (내부 저장소 복사 완료, ${ModelStore.sizeBytes(this) / (1024 * 1024)}MB)"
        } else {
            "아직 복사 전 — 감지를 시작하면 자동으로 복사돼요 (약 250MB)"
        }
    }

    private fun refreshStatus() {
        if (!::statusView.isInitialized) return
        statusView.text = "상태: ${WakeService.status}\n" +
            "엔진: Vosk 오프라인 (문법 제한 키워드 스포팅)\n" +
            "호출어: '${WakeService.WAKE_PHRASE}'\n" +
            "모델: ${ModelStore.MODEL_ID} — ${modelStatusText()}\n" +
            "대상 앱: ${Prefs.targetPackage(this)}"
        a11yStatusView?.text = "접근성 서비스: " +
            if (CallButtonService.isEnabled(this)) "켜짐 — 통화 자동 연결 준비 완료"
            else "꺼짐 — 아래 버튼으로 설정에서 켜야 통화 자동 연결이 돼요"
        checklistView?.text = buildChecklist()
        logView.text = "— 최근 로그 —\n" + WakeLog.read(this)
    }

    private fun buildChecklist(): String {
        fun mark(ok: Boolean) = if (ok) "✓" else "✗"
        val pm = getSystemService(PowerManager::class.java)
        val nm = getSystemService(NotificationManager::class.java)
        val mic = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        val noti = Build.VERSION.SDK_INT < 33 ||
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        val overlay = Settings.canDrawOverlays(this)
        val fsi = Build.VERSION.SDK_INT < 34 || nm?.canUseFullScreenIntent() == true
        val battery = pm?.isIgnoringBatteryOptimizations(packageName) == true
        val a11y = CallButtonService.isEnabled(this)
        return listOf(
            "${mark(mic)} 마이크 권한",
            "${mark(noti)} 알림 권한",
            "${mark(overlay)} 다른 앱 위에 표시 (직접 실행)",
            "${mark(fsi)} 전체화면 알림",
            "${mark(battery)} 배터리 최적화 제외",
            "${mark(a11y)} 접근성 서비스 (통화 자동 연결 — 막히면 앱 정보에서 '제한된 설정 허용' 먼저)",
            "${mark(ModelStore.isReady(this))} 음성 모델 (감지 시작하면 자동 준비됨)"
        ).joinToString("\n")
    }

    private fun copyDiagnostics() {
        val pm = getSystemService(PowerManager::class.java)
        val nm = getSystemService(NotificationManager::class.java)
        val text = buildString {
            appendLine("== 미스킴 호출어 진단 ==")
            appendLine("버전: ${packageManager.getPackageInfo(packageName, 0).versionName}")
            appendLine("서비스 상태: ${WakeService.status} (running=${WakeService.running})")
            appendLine("엔진: Vosk / 모델: ${ModelStore.MODEL_ID}")
            appendLine("모델 준비: ${ModelStore.isReady(this@MainActivity)} (${ModelStore.sizeBytes(this@MainActivity)} bytes)")
            appendLine("문법: ${WakeService.GRAMMAR} / 쿨다운: ${Prefs.cooldownSec(this@MainActivity)}초 / 신뢰도 임계값: ${Prefs.threshold(this@MainActivity)}")
            appendLine("대상 패키지: ${Prefs.targetPackage(this@MainActivity)}")
            appendLine("통화 자동 연결: ${Prefs.autoCall(this@MainActivity)} / 접근성 켜짐: ${CallButtonService.isEnabled(this@MainActivity)} / 무장: ${Prefs.armedUntil(this@MainActivity)} / 통화중: ${Prefs.callActive(this@MainActivity)}")
            // 대상 앱의 exported 액티비티 목록 — 통화 화면으로 바로 가는 진입점이 있는지 확인용 (Claude 리뷰 제안)
            try {
                val pi = packageManager.getPackageInfo(Prefs.targetPackage(this@MainActivity), PackageManager.GET_ACTIVITIES)
                val acts = pi.activities?.filter { it.exported }?.map { it.name } ?: emptyList()
                appendLine("대상 앱 exported 액티비티 ${acts.size}개: ${acts.joinToString(", ")}")
            } catch (e: Exception) {
                appendLine("대상 앱 액티비티 조회 실패: ${e.javaClass.simpleName}")
            }
            appendLine("마이크 권한: ${checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED}")
            appendLine("위에 표시: ${Settings.canDrawOverlays(this@MainActivity)}")
            appendLine("전체화면 알림: ${if (Build.VERSION.SDK_INT >= 34) nm?.canUseFullScreenIntent() else "n/a"}")
            appendLine("배터리 최적화 제외: ${pm?.isIgnoringBatteryOptimizations(packageName)}")
            appendLine("— 로그 —")
            append(WakeLog.read(this@MainActivity))
        }
        val cm = getSystemService(ClipboardManager::class.java)
        cm?.setPrimaryClip(ClipData.newPlainText("wakeword-diag", text))
        toast("진단 기록을 복사했어요")
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
}
