package com.exyvolt.app.core

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface

/** Common 1080 px report grid. All captions and measured values stay in the localized renderer. */
internal fun Canvas.instrumentSheet(finish: InstrumentFinish, index: String) {
    drawColor(finish.base)
    val p = Paint(Paint.ANTI_ALIAS_FLAG)
    p.color = finish.paper
    drawRect(48f, 48f, width - 48f, height - 48f, p)
    p.typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
    p.textSize = 21f
    p.color = finish.ink
    drawText(index, 120f, 99f, p)
    p.strokeWidth = 2f
    for (i in 0..80) {
        val x = 200f + i * 9.5f
        val tick = when { i % 10 == 0 -> 24f; i % 5 == 0 -> 16f; else -> 8f }
        p.color = if (i == 0) finish.red else finish.muted
        drawLine(x, 102f - tick, x, 102f, p)
    }
    p.color = finish.red
    drawRect(74f, height - 91f, 106f, height - 83f, p)
}

internal fun Canvas.reportRule(finish: InstrumentFinish, y: Float) {
    val p = Paint().apply { color = finish.rule; strokeWidth = 2f }
    drawLine(120f, y, 960f, y, p)
}
