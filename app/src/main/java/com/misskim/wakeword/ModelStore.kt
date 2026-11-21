package com.misskim.wakeword

import android.content.Context
import java.io.File
import java.io.FileOutputStream

/**
 * 번들된 Vosk 한국어 소형 모델(assets/model-ko)을 filesDir로 복사하고 경로를 제공한다.
 * 모델은 약 250MB라 첫 실행 복사에 시간이 걸린다. 복사가 끝난 뒤에만 버전 마커를 써서
 * 중간에 죽어도 다음 실행에서 다시 복사하게 한다.
 */
object ModelStore {
    const val ASSET_DIR = "model-ko"
    const val MODEL_ID = "vosk-model-small-ko-0.22"
    private const val MARKER = ".model-version"

    fun modelDir(ctx: Context): File = File(ctx.filesDir, ASSET_DIR)

    fun isReady(ctx: Context): Boolean {
        val dir = modelDir(ctx)
        val marker = File(dir, MARKER)
        return File(dir, "am/final.mdl").exists() &&
            marker.exists() &&
            runCatching { marker.readText().trim() }.getOrNull() == MODEL_ID
    }

    fun sizeBytes(ctx: Context): Long = dirSize(modelDir(ctx))

    private fun dirSize(f: File): Long = when {
        !f.exists() -> 0L
        f.isFile -> f.length()
        else -> f.listFiles()?.sumOf { dirSize(it) } ?: 0L
    }

    /** 준비가 안 됐으면 assets에서 통째로 복사한다. 워커 스레드에서 호출할 것. */
    fun ensureCopied(ctx: Context): File {
        val dir = modelDir(ctx)
        if (isReady(ctx)) return dir
        dir.deleteRecursively()
        dir.mkdirs()
        copyAssetDir(ctx, ASSET_DIR, dir)
        File(dir, MARKER).writeText(MODEL_ID)
        WakeLog.log(ctx, "모델 복사 완료: ${dir.absolutePath} (${sizeBytes(ctx)} bytes)")
        return dir
    }

    private fun copyAssetDir(ctx: Context, assetPath: String, dest: File) {
        val children = ctx.assets.list(assetPath) ?: emptyArray()
        if (children.isEmpty()) {
            // 자식이 없으면 파일로 간주하고 복사한다 (모델 안에 빈 디렉터리는 없다)
            ctx.assets.open(assetPath).use { input ->
                FileOutputStream(dest).use { out -> input.copyTo(out, 64 * 1024) }
            }
            return
        }
        dest.mkdirs()
        for (child in children) {
            copyAssetDir(ctx, "$assetPath/$child", File(dest, child))
        }
    }
}
