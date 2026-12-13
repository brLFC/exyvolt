package com.exyvolt.app.ui

import com.exyvolt.app.core.InstrumentFinish
import com.exyvolt.app.core.instrumentSheet
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import java.io.File
import java.io.FileOutputStream

/** Single domain line rendered onto the Silicon Quality PNG summary card. */
internal data class SiliconDomainCardRow(
    val label: String,
    val group: Int?,
    val marginText: String,
    val negativeMargin: Boolean,
    val subText: String
)

/** Pre-localized model rendered onto the Silicon Quality PNG summary card. */
internal data class SiliconQualityCardSpec(
    val headerTitle: String,
    val chipLine: String,
    val metaLine: String,
    val heroValue: String,
    val heroSubtitle: String,
    val groupCount: Int,
    val domains: List<SiliconDomainCardRow>,
    val uvNotice: String? = null,
    val otherGroupsLine: String? = null,
    val footerLeft: String,
    val footerRight: String
)

/**
 * Renders the ExyVolt PNG instrument report for Silicon Quality (1080×1350 minimum,
 * expanding vertically if a chip exposes more domains than fit comfortably in 4:5).
 */
internal object SiliconCardRenderer {
    const val CARD_WIDTH = 1080
    const val MIN_HEIGHT = 1350
    private const val OUTER_PAD = 64f
    private const val CONTENT_LEFT = 120f
    private const val CONTENT_RIGHT = 960f
    private const val CONTENT_WIDTH = CONTENT_RIGHT - CONTENT_LEFT
    private const val DOMAIN_START_Y = 482f
    private const val ROW_HEIGHT = 98f

    /** Computes canvas height so all domains, notices, and footer fit without clipping. */
    fun computeHeight(domainCount: Int, hasUvNotice: Boolean, hasOtherGroups: Boolean): Int {
        val extras = (if (hasUvNotice) 48f else 0f) + (if (hasOtherGroups) 48f else 0f)
        val needed = DOMAIN_START_Y + domainCount * ROW_HEIGHT + extras + 160f
        return maxOf(MIN_HEIGHT, needed.toInt())
    }

    /** Renders [spec] into [outFile] as a 100%-quality PNG. */
    fun renderPng(spec: SiliconQualityCardSpec, outFile: File, finish: InstrumentFinish = InstrumentFinish.LIGHT): File {
        val w = CARD_WIDTH
        val h = computeHeight(
            domainCount = spec.domains.size,
            hasUvNotice = !spec.uvNotice.isNullOrBlank(),
            hasOtherGroups = !spec.otherGroupsLine.isNullOrBlank()
        )
        outFile.parentFile?.mkdirs()
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        try {
            val c = Canvas(bmp)

            c.instrumentSheet(finish, "03")

            val mono = Typeface.MONOSPACE
            val sans = Typeface.SANS_SERIF

            val headerP = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = finish.red
                typeface = Typeface.create(mono, Typeface.BOLD)
                textSize = 30f
                letterSpacing = 0.14f
            }
            val chipP = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = finish.ink
                typeface = Typeface.create(sans, Typeface.BOLD)
                textSize = 38f
            }
            val metaP = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = finish.muted
                typeface = mono
                textSize = 24f
            }
            val heroP = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = finish.ink
                typeface = Typeface.create(mono, Typeface.BOLD)
                textSize = 86f
            }
            val heroSubP = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = finish.red
                typeface = sans
                textSize = 27f
            }
            val dividerP = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = finish.rule
                strokeWidth = 2f
            }
            val rowDividerP = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = finish.rule
                strokeWidth = 1.5f
            }

            drawFittedLeft(c, spec.headerTitle, CONTENT_LEFT, 152f, CONTENT_WIDTH, headerP, 20f)
            drawFittedLeft(c, spec.chipLine, CONTENT_LEFT, 214f, CONTENT_WIDTH, chipP, 24f)
            if (spec.metaLine.isNotBlank()) {
                drawFittedLeft(c, spec.metaLine, CONTENT_LEFT, 254f, CONTENT_WIDTH, metaP, 18f)
            }
            drawFittedLeft(c, spec.heroValue, CONTENT_LEFT, 358f, CONTENT_WIDTH, heroP, 48f)
            if (spec.heroSubtitle.isNotBlank()) {
                drawFittedLeft(c, spec.heroSubtitle, CONTENT_LEFT, 408f, CONTENT_WIDTH, heroSubP, 19f)
            }
            c.drawLine(CONTENT_LEFT, 444f, CONTENT_RIGHT, 444f, dividerP)

            // Domain rows with ASV group badge and segmented group bar.
            val domLabelP = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = finish.ink
                typeface = Typeface.create(sans, Typeface.BOLD)
                textSize = 28f
            }
            val badgeFillP = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = finish.paper }
            val badgeRimP = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                strokeWidth = 1.6f
                color = finish.red
            }
            val badgeTextP = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = finish.red
                typeface = Typeface.create(mono, Typeface.BOLD)
                textSize = 22f
            }
            val marginOkP = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = finish.ink
                typeface = Typeface.create(mono, Typeface.BOLD)
                textSize = 31f
            }
            val marginWarnP = Paint(marginOkP).apply { color = finish.amber }
            val marginDimP = Paint(marginOkP).apply { color = finish.muted }
            val subRightP = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = finish.muted
                typeface = mono
                textSize = 21f
            }
            val barLitP = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = finish.red }
            val barDimP = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = finish.rule }

            val segments = spec.groupCount.coerceIn(2, 16)
            var y = DOMAIN_START_Y
            spec.domains.forEachIndexed { idx, row ->
                val topBaseline = y + 26f
                val labelW = drawFittedLeft(c, row.label, CONTENT_LEFT, topBaseline, 360f, domLabelP, 20f)

                val grpText = row.group?.let { "G$it" } ?: "G?"
                val badgeLeft = CONTENT_LEFT + labelW + 16f
                val grpW = badgeTextP.measureText(grpText)
                val badgeRect = RectF(badgeLeft, topBaseline - 25f, badgeLeft + grpW + 22f, topBaseline + 7f)
                c.drawRect(badgeRect, badgeFillP)
                c.drawRect(badgeRect, badgeRimP)
                c.drawText(grpText, badgeLeft + 11f, topBaseline - 2f, badgeTextP)

                val mPaint = when {
                    row.marginText == "—" -> marginDimP
                    row.negativeMargin -> marginWarnP
                    else -> marginOkP
                }
                drawFittedRight(c, row.marginText, CONTENT_RIGHT, topBaseline, 300f, mPaint, 22f)

                // Segmented ASV group bar on left, anchors/source subtext on right.
                val barWidth = 440f
                val gap = 4f
                val segW = (barWidth - gap * (segments - 1)) / segments
                val barTop = y + 50f
                val barBot = barTop + 11f
                for (i in 0 until segments) {
                    val sx = CONTENT_LEFT + i * (segW + gap)
                    val lit = row.group != null && i <= row.group
                    c.drawRect(RectF(sx, barTop, sx + segW, barBot), if (lit) barLitP else barDimP)
                }
                if (row.subText.isNotBlank()) {
                    drawFittedRight(c, row.subText, CONTENT_RIGHT, y + 63f, 380f, subRightP, 16f)
                }

                if (idx < spec.domains.lastIndex) {
                    c.drawLine(CONTENT_LEFT, y + ROW_HEIGHT - 12f, CONTENT_RIGHT, y + ROW_HEIGHT - 12f, rowDividerP)
                }
                y += ROW_HEIGHT
            }

            if (!spec.uvNotice.isNullOrBlank()) {
                val warnP = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = finish.amber
                    typeface = sans
                    textSize = 22f
                }
                y += 18f
                drawFittedLeft(c, spec.uvNotice, CONTENT_LEFT, y, CONTENT_WIDTH, warnP, 16f)
                y += 30f
            }

            if (!spec.otherGroupsLine.isNullOrBlank()) {
                val otherP = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = finish.muted
                    typeface = mono
                    textSize = 21f
                }
                y += 18f
                drawFittedLeft(c, spec.otherGroupsLine, CONTENT_LEFT, y, CONTENT_WIDTH - 4f, otherP, 11f)
            }

            // Footer pinned cleanly to the bottom of the report.
            val footerY = h - OUTER_PAD - 44f
            c.drawLine(CONTENT_LEFT, footerY - 36f, CONTENT_RIGHT, footerY - 36f, rowDividerP)
            val footerP = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = finish.muted
                typeface = mono
                textSize = 22f
            }
            drawFittedLeft(c, spec.footerLeft, CONTENT_LEFT, footerY, CONTENT_WIDTH * 0.48f, footerP, 16f)
            if (spec.footerRight.isNotBlank()) {
                drawFittedRight(c, spec.footerRight, CONTENT_RIGHT, footerY, CONTENT_WIDTH * 0.48f, footerP, 16f)
            }

            FileOutputStream(outFile).use { out -> bmp.compress(Bitmap.CompressFormat.PNG, 100, out) }
        } finally {
            bmp.recycle()
        }
        return outFile
    }

    private fun drawFittedLeft(
        c: Canvas,
        text: String,
        x: Float,
        y: Float,
        maxWidth: Float,
        base: Paint,
        minSize: Float
    ): Float {
        val p = fittedPaint(base, text, maxWidth, minSize)
        c.drawText(text, x, y, p)
        return p.measureText(text)
    }

    private fun drawFittedRight(
        c: Canvas,
        text: String,
        rightX: Float,
        y: Float,
        maxWidth: Float,
        base: Paint,
        minSize: Float
    ) {
        val p = fittedPaint(base, text, maxWidth, minSize)
        val w = p.measureText(text)
        c.drawText(text, rightX - w, y, p)
    }

    private fun fittedPaint(base: Paint, text: String, maxWidth: Float, minSize: Float): Paint {
        val p = Paint(base)
        val cur = p.measureText(text)
        if (cur > maxWidth && cur > 0f) {
            p.textSize = (base.textSize * (maxWidth / cur)).coerceAtLeast(minSize)
        }
        return p
    }
}
