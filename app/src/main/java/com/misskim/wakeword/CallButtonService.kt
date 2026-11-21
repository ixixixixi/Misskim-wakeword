package com.misskim.wakeword

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityManager
import android.view.accessibility.AccessibilityNodeInfo
import android.accessibilityservice.AccessibilityServiceInfo

/**
 * 통화 버튼 자동 클릭 접근성 서비스 (v0.3.0).
 *
 * WakeService가 호출어를 감지하면 Prefs에 30초 무장(armedUntil)을 걸고 마이크를 넘긴 뒤 대상 앱을 연다.
 * 이 서비스는 무장 상태에서 대상 앱 창이 뜰 때만 노드 트리를 탐색해 통화 버튼 후보를 클릭한다.
 * 무장이 없으면(평소) 아무것도 하지 않는다 — 대상 앱을 평소에 쓸 때 간섭하지 않기 위한 핵심 가드.
 * 클릭 성공 시 callActive를 세우고, 대상 앱에서 이탈하면 WakeService에 감지 재개를 요청한다.
 * 버튼 식별이 안 될 때를 대비해, 무장 중 처음 보는 화면의 클릭 가능 노드를 로그에 덤프한다.
 */
class CallButtonService : AccessibilityService() {

    companion object {
        /** 시스템 접근성 설정에서 이 서비스가 켜져 있는지. */
        fun isEnabled(ctx: Context): Boolean {
            val am = ctx.getSystemService(AccessibilityManager::class.java) ?: return false
            val list = try {
                am.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK)
            } catch (_: Exception) { return false }
            return list.any { it.resolveInfo.serviceInfo.packageName == ctx.packageName }
        }

        private val STRONG = listOf("음성 통화", "음성통화", "voice call")
        private val WEAK = listOf("통화", "음성", "voice", "call", "talk", "대화")
        private val NEGATIVE = listOf("종료", "끊", "end call", "endcall")
    }

    private var lastScanMs: Long = 0
    private var dumpedArmKey: Long = 0

    override fun onInterrupt() { }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        val pkg = event.packageName?.toString() ?: return
        val target = Prefs.targetPackage(this)

        // 통화 중 대상 앱을 벗어나면 감지 재개 (통화 종료의 근사 신호).
        // 단, 클릭 직후 통화 화면 전환 과정의 순간적인 창 이벤트에 속지 않도록 5초 유예를 둔다
        // (v0.3.3 — 실기기 로그에서 클릭 1초 만에 이탈로 오판해 통화 시작 중 엔진이 재시작된 사례).
        if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED &&
            pkg != target && Prefs.callActive(this) &&
            System.currentTimeMillis() - Prefs.callClickedAt(this) > 5_000
        ) {
            Prefs.setCallActive(this, false)
            WakeLog.log(this, "대상 앱 이탈 — 통화 종료로 보고 감지 재개 요청")
            WakeService.resumeAfterCall(this)
            return
        }
        if (pkg != target) return
        if (!Prefs.autoCall(this)) return
        val armedUntil = Prefs.armedUntil(this)
        if (System.currentTimeMillis() > armedUntil) return

        // 무장 중: 화면 변화 이벤트마다 최대 250ms 간격으로 탐색
        val now = System.currentTimeMillis()
        if (now - lastScanMs < 250) return
        lastScanMs = now
        val root = rootInActiveWindow ?: return
        try {
            val best = findBestCandidate(root)
            // 덤프는 확정 버튼을 못 찾았을 때만 (식별용) — 찾으면 로그를 남기지 않아 로그가 짧게 유지된다 (v0.3.4)
            val confirmed = best != null && best.viewIdResourceName == "hatch-voice-call-button"
            if (!confirmed && dumpedArmKey != armedUntil) {
                dumpedArmKey = armedUntil
                dumpClickableNodes(root)
            }
            if (best != null) {
                val desc = describe(best)
                val ok = clickWithAncestors(best)
                WakeLog.log(this, "통화 버튼 자동 클릭 ${if (ok) "성공" else "실패"}: $desc")
                if (ok) {
                    Prefs.setArmedUntil(this, 0L)
                    Prefs.setCallActive(this, true)
                    Prefs.setCallClickedAt(this, System.currentTimeMillis())
                }
            }
        } catch (e: Exception) {
            WakeLog.log(this, "통화 버튼 탐색 오류: ${e.javaClass.simpleName}")
        } finally {
            try { root.recycle() } catch (_: Exception) { }
        }
    }

    private fun describe(n: AccessibilityNodeInfo): String {
        val id = n.viewIdResourceName ?: "-"
        val txt = n.text?.toString() ?: ""
        val dsc = n.contentDescription?.toString() ?: ""
        return "id=$id text='$txt' desc='$dsc' clickable=${n.isClickable} class=${n.className}"
    }

    private fun dumpClickableNodes(root: AccessibilityNodeInfo) {
        // 버튼 식별용 덤프 (v0.3.3 프라이버시 수정): 클릭 가능하거나 id·설명(desc)이 있는 노드만 기록한다.
        // 채팅 본문 같은 순수 텍스트 노드(text만 있고 클릭 불가)는 기록하지 않는다 — 초기 버전이 대화 내용을
        // 로그에 남긴 문제(2026-11-21 사용자 지적)의 재발 방지.
        val lines = mutableListOf<String>()
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        while (queue.isNotEmpty() && lines.size < 25) {
            val n = queue.removeFirst()
            val buttonLike = n.isClickable || !n.viewIdResourceName.isNullOrBlank() ||
                !n.contentDescription.isNullOrBlank()
            if (buttonLike) lines.add(describe(n))
            for (i in 0 until n.childCount) {
                val c = n.getChild(i) ?: continue
                queue.add(c)
            }
        }
        WakeLog.log(this, "화면 노드 덤프 (버튼만):\n" + lines.joinToString("\n"))
    }

    private fun score(n: AccessibilityNodeInfo): Int {
        val id = n.viewIdResourceName?.lowercase() ?: ""
        val desc = n.contentDescription?.toString()?.lowercase() ?: ""
        val text = n.text?.toString()?.lowercase() ?: ""
        val all = "$desc $text"
        if (NEGATIVE.any { all.contains(it) }) return -10
        // 실기기 로그로 확정된 실제 통화 버튼 id (2026-11-21) — 이건 단독으로 확정 매칭
        if (id == "hatch-voice-call-button") return 10
        var s = 0
        if (id.contains("voice")) s += 3
        if (id.contains("call")) s += 3
        if (STRONG.any { all.contains(it) }) s += 4
        if (WEAK.any { desc.contains(it) }) s += 2
        else if (WEAK.any { text.contains(it) }) s += 1
        if (n.isClickable) s += 1
        return s
    }

    private fun findBestCandidate(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        var best: AccessibilityNodeInfo? = null
        var bestScore = 3 // 최소 점수 — 약한 단서만으로는 누르지 않는다
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        while (queue.isNotEmpty()) {
            val n = queue.removeFirst()
            val s = score(n)
            if (s > bestScore) { bestScore = s; best = n }
            for (i in 0 until n.childCount) {
                val c = n.getChild(i) ?: continue
                queue.add(c)
            }
        }
        return best
    }

    /** 노드 자체가 클릭 가능하면 누르고, 아니면 클릭 가능한 조상을 찾아 누른다. */
    private fun clickWithAncestors(node: AccessibilityNodeInfo): Boolean {
        var cur: AccessibilityNodeInfo? = node
        var depth = 0
        while (cur != null && depth < 6) {
            if (cur.isClickable) {
                return try {
                    cur.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                } catch (_: Exception) { false }
            }
            cur = cur.parent
            depth++
        }
        return false
    }
}
