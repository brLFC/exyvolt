package com.exyvolt.app.ui

import androidx.annotation.StringRes
import com.exyvolt.app.R

/**
 * Cards available on the customizable Dashboard. [half] = half-width (two side by side).
 * The id is persisted in SharedPreferences: never rename an existing id.
 */
enum class DashCard(
    val id: String,
    @StringRes val titleRes: Int,
    @StringRes val hintRes: Int,
    val half: Boolean = false
) {
    GPU_CURVE("gpu_curve", R.string.dash_card_gpu_curve_title, R.string.dash_card_gpu_curve_hint),
    CPU_PRIME("cpu_prime", R.string.dash_card_cpu_prime_title, R.string.dash_card_cpu_prime_hint, half = true),
    POWER("power", R.string.dash_card_power_title, R.string.dash_card_power_hint, half = true),
    SIOP("siop", R.string.dash_card_siop_title, R.string.dash_card_siop_hint, half = true),
    CURVE_STATUS("curve_status", R.string.dash_card_curve_status_title, R.string.dash_card_curve_status_hint, half = true),
    POWER_BLOCKS("power_blocks", R.string.dash_card_power_blocks_title, R.string.dash_card_power_blocks_hint),
    TEMPS("temps", R.string.dash_card_temps_title, R.string.dash_card_temps_hint, half = true),
    BATTERY("battery", R.string.dash_card_battery_title, R.string.dash_card_battery_hint, half = true),
    GPU("gpu", R.string.dash_card_gpu_title, R.string.dash_card_gpu_hint, half = true),
    MEMORY("memory", R.string.dash_card_memory_title, R.string.dash_card_memory_hint, half = true),
    CPU_CLUSTERS("cpu_clusters", R.string.dash_card_cpu_clusters_title, R.string.dash_card_cpu_clusters_hint),
    SILICON("silicon", R.string.dash_card_silicon_title, R.string.dash_card_silicon_hint, half = true),
    DNA("dna", R.string.dash_card_dna_title, R.string.dash_card_dna_hint, half = true),
    SHORTCUTS("shortcuts", R.string.dash_card_shortcuts_title, R.string.dash_card_shortcuts_hint);

    companion object {
        val DEFAULT = listOf(GPU_CURVE, CPU_PRIME, POWER, SIOP, CURVE_STATUS)
        private val byId = entries.associateBy { it.id }
        fun fromId(id: String): DashCard? = byId[id.trim()]
    }
}

object DashLayout {
    const val PREF_KEY = "dash_cards"

    /** Persisted string -> card list (unknown or duplicate ids are ignored). */
    fun decode(saved: String?): List<DashCard> {
        if (saved == null) return DashCard.DEFAULT
        if (saved.isBlank()) return emptyList()
        return saved.split(',').mapNotNull(DashCard::fromId).distinct()
    }

    fun encode(cards: List<DashCard>): String = cards.distinct().joinToString(",") { it.id }

    fun add(cards: List<DashCard>, card: DashCard): List<DashCard> = if (card in cards) cards else cards + card

    fun remove(cards: List<DashCard>, card: DashCard): List<DashCard> = cards - card

    /** Moves [card] one slot up (delta = -1) or down (delta = +1). */
    fun move(cards: List<DashCard>, card: DashCard, delta: Int): List<DashCard> {
        val i = cards.indexOf(card)
        val j = i + delta
        if (i < 0 || j !in cards.indices) return cards
        return cards.toMutableList().apply { add(j, removeAt(i)) }
    }

    fun available(cards: List<DashCard>): List<DashCard> = DashCard.entries.filter { it !in cards }

    /** Display rows: consecutive half-width cards pair into a two-column row. */
    fun rows(cards: List<DashCard>): List<List<DashCard>> {
        val out = mutableListOf<List<DashCard>>()
        var pending: DashCard? = null
        cards.forEach { c ->
            if (!c.half) {
                pending?.let { out += listOf(it); pending = null }
                out += listOf(c)
            } else if (pending == null) {
                pending = c
            } else {
                out += listOf(pending!!, c)
                pending = null
            }
        }
        pending?.let { out += listOf(it) }
        return out
    }
}
