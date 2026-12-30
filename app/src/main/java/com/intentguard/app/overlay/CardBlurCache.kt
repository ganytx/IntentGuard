package com.intentguard.app.overlay

import android.graphics.Bitmap
import android.util.LruCache
import com.intentguard.app.data.model.CardSnapshot

/**
 * 黑白褪色模式卡片缓存（v3.5）：
 * - 直接从 Android 14+ takeScreenshotOfWindow() 截取纯净 B 站卡片区域；
 * - 保留清晰 1/2 分辨率（约 280×320px，零糊块、极速裁剪 <1.5ms），
 *   由 GPU ColorMatrix(saturation=0) 实时转为柔和低饱和黑白灰度，视觉克制自然，即使有轻微延迟或微动也不突兀。
 */
object CardBlurCache {
    private val cache = LruCache<String, Bitmap>(48)

    fun get(cardKey: String): Bitmap? = cache.get(cardKey)

    fun has(cardKey: String): Boolean = cache.get(cardKey) != null

    fun clear() {
        cache.evictAll()
    }

    /**
     * 从窗口（或整屏）快照中批量裁剪卡片区域并缓存清晰缩略图供 GPU 黑白褪色渲染。
     */
    fun captureBlurredCards(
        sourceBitmap: Bitmap,
        cards: List<CardSnapshot>,
        offsetX: Int = 0,
        offsetY: Int = 0
    ): Int {
        val sw = sourceBitmap.width
        val sh = sourceBitmap.height
        if (sw <= 4 || sh <= 4) return 0

        var captured = 0
        for (card in cards) {
            if (cache.get(card.cardKey) != null) continue
            val l = (card.boundsLeft - offsetX).coerceIn(0, sw - 2)
            val t = (card.boundsTop - offsetY).coerceIn(0, sh - 2)
            val r = (card.boundsRight - offsetX).coerceIn(l + 2, sw)
            val b = (card.boundsBottom - offsetY).coerceIn(t + 2, sh)
            val cw = r - l
            val ch = b - t
            if (cw < 40 || ch < 40) continue

            try {
                val cropped = Bitmap.createBitmap(sourceBitmap, l, t, cw, ch)
                val targetW = (cw / 2).coerceIn(140, 480)
                val targetH = (ch / 2).coerceIn(140, 480)
                val scaled = Bitmap.createScaledBitmap(cropped, targetW, targetH, true)
                if (scaled !== cropped) cropped.recycle()
                cache.put(card.cardKey, scaled)
                captured++
            } catch (_: Throwable) {
            }
        }
        return captured
    }
}
