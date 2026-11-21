package com.misskim.wakeword

import android.content.Context
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** 이벤트 로그: filesDir/wakeword.log, 최근 120줄 유지 (v0.3.4에서 단축). 진단 기록 복사에 쓰인다. */
object WakeLog {
    private const val MAX_LINES = 120
    private val fmt = SimpleDateFormat("MM-dd HH:mm:ss", Locale.KOREA)

    private fun file(ctx: Context) = File(ctx.filesDir, "wakeword.log")

    @Synchronized
    fun log(ctx: Context, msg: String) {
        try {
            val f = file(ctx)
            val lines = if (f.exists()) f.readLines().toMutableList() else mutableListOf()
            lines.add("${fmt.format(Date())} $msg")
            while (lines.size > MAX_LINES) lines.removeAt(0)
            f.writeText(lines.joinToString("\n") + "\n")
        } catch (_: Exception) {
            // 로그 실패가 본 기능을 막지 않게 한다
        }
    }

    fun read(ctx: Context): String = try {
        val f = file(ctx)
        if (f.exists()) f.readText().trim() else "(로그 없음)"
    } catch (e: Exception) {
        "(로그 읽기 실패: ${e.message})"
    }

    /** 로그 전체 삭제 (v0.3.4). */
    @Synchronized
    fun clear(ctx: Context) {
        try { file(ctx).delete() } catch (_: Exception) { }
    }
}
