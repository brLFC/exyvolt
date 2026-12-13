package com.exyvolt.app.core

/** Opaque ARGB inks shared by Compose and the offscreen report renderers. */
enum class InstrumentFinish(
    val base: Int, val paper: Int, val ink: Int, val muted: Int, val rule: Int,
    val red: Int, val amber: Int, val signal: Int
) {
    LIGHT(0xFFE4E3DD.toInt(), 0xFFF6F5F0.toInt(), 0xFF191A18.toInt(), 0xFF585954.toInt(),
        0xFFCBCBC4.toInt(), 0xFFBD2519.toInt(), 0xFF895000.toInt(), 0xFF006553.toInt()),
    DARK(0xFF101110.toInt(), 0xFF20211F.toInt(), 0xFFF3F2EB.toInt(), 0xFFB9BAB3.toInt(),
        0xFF454643.toInt(), 0xFFFF6652.toInt(), 0xFFFFBB58.toInt(), 0xFF78D7B7.toInt())
}

enum class Appearance {
    SYSTEM, LIGHT, DARK;

    fun finish(night: Boolean): InstrumentFinish =
        if (this == DARK || (this == SYSTEM && night)) InstrumentFinish.DARK else InstrumentFinish.LIGHT
}
