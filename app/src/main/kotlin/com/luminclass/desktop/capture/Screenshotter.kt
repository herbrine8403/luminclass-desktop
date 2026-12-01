package com.luminclass.desktop.capture

import com.luminclass.desktop.core.Paths
import com.luminclass.desktop.session.ShotRef
import java.awt.GraphicsEnvironment
import java.awt.Rectangle
import java.awt.RenderingHints
import java.awt.Robot
import java.awt.image.BufferedImage
import java.io.File
import javax.imageio.IIOImage
import javax.imageio.ImageIO
import javax.imageio.ImageWriteParam

/**
 * 定时截屏 + 感知哈希去重。
 *
 * 目的不是录屏，而是给课后摘要提供「黑板/投影上写了什么」的线索。
 * 一节课 40 分钟按 90 秒一抓会有 26 张，其中大半是同一个 PPT 页面，
 * 所以先算 64 位 dHash，和上一张差得太少就丢掉。
 */
class Screenshotter(
    private val dir: File,
    private val maxPerLesson: Int = 60,
    private val maxWidth: Int = 1600
) {
    private var lastHash = 0L
    private var saved = 0
    private var robot: Robot? = null

    private fun robot(): Robot? {
        if (robot != null) return robot
        if (GraphicsEnvironment.isHeadless()) return null
        return runCatching { Robot() }.onFailure { Paths.log("shot", "Robot 初始化失败: ${it.message}") }.getOrNull()
            .also { robot = it }
    }

    fun capture(atMs: Long, force: Boolean = false): ShotRef? {
        if (saved >= maxPerLesson) return null
        val r = robot() ?: return null
        val bounds = runCatching {
            GraphicsEnvironment.getLocalGraphicsEnvironment().defaultScreenDevice.defaultConfiguration.bounds
        }.getOrDefault(Rectangle(0, 0, 1920, 1080))

        val raw = runCatching { r.createScreenCapture(bounds) }.getOrNull() ?: return null
        val hash = dHash(raw)
        if (!force && lastHash != 0L && java.lang.Long.bitCount(hash xor lastHash) < 6) return null

        val scaled = scaleToWidth(raw, maxWidth)
        dir.mkdirs()
        val file = File(dir, "shot-${atMs}.jpg")
        runCatching {
            val writer = ImageIO.getImageWritersByFormatName("jpg").next()
            ImageIO.createImageOutputStream(file).use { out ->
                writer.output = out
                val param = writer.defaultWriteParam.apply {
                    compressionMode = ImageWriteParam.MODE_EXPLICIT
                    compressionQuality = 0.72f
                }
                writer.write(null, IIOImage(scaled, null, null), param)
            }
            writer.dispose()
        }.onFailure {
            Paths.log("shot", "写图失败: ${it.message}")
            return null
        }

        lastHash = hash
        saved++
        return ShotRef(file.name, atMs, hash.toString(16))
    }

    private fun scaleToWidth(img: BufferedImage, width: Int): BufferedImage {
        if (img.width <= width) return img
        val h = (img.height.toDouble() * width / img.width).toInt().coerceAtLeast(1)
        val out = BufferedImage(width, h, BufferedImage.TYPE_INT_RGB)
        val g = out.createGraphics()
        g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR)
        g.drawImage(img, 0, 0, width, h, null)
        g.dispose()
        return out
    }

    /** 64 位差值哈希：缩到 9x8 灰度，逐行比较相邻像素。 */
    private fun dHash(img: BufferedImage): Long {
        val w = 9
        val h = 8
        val small = BufferedImage(w, h, BufferedImage.TYPE_BYTE_GRAY)
        val g = small.createGraphics()
        g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR)
        g.drawImage(img, 0, 0, w, h, null)
        g.dispose()

        var hash = 0L
        var bit = 0
        for (y in 0 until h) {
            for (x in 0 until w - 1) {
                val a = small.getRaster().getSample(x, y, 0)
                val b = small.getRaster().getSample(x + 1, y, 0)
                if (a > b) hash = hash or (1L shl bit)
                bit++
            }
        }
        return hash
    }
}
