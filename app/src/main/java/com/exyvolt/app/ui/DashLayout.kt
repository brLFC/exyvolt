package com.exyvolt.app.ui

/**
 * Cards available on the customizable Dashboard. [half] = half-width (two side by side).
 * The id is persisted in SharedPreferences: never rename an existing id.
 */
enum class DashCard(val id: String, val title: String, val hint: String, val half: Boolean = false) {
    GPU_CURVE("gpu_curve", "Curva da GPU", "Gráfico e chave fábrica / undervolt"),
    CPU_PRIME("cpu_prime", "Prime", "Clock e temperatura do núcleo Prime", half = true),
    POWER("power", "Energia", "Potência da bateria agora", half = true),
    SIOP("siop", "SIOP e carga", "Limite de pele e pausa de carga", half = true),
    CURVE_STATUS("curve_status", "Curva", "Origem, te_gguard e boot", half = true),
    POWER_BLOCKS("power_blocks", "Potência por bloco", "GPU, Prime e clusters em W"),
    TEMPS("temps", "Temperaturas", "Prime, GPU e bateria", half = true),
    BATTERY("battery", "Bateria", "Carga, temperatura e corrente", half = true),
    GPU("gpu", "GPU", "Clock, faixa e governador", half = true),
    MEMORY("memory", "Memória e cache", "Clock da MIF e do DSU", half = true),
    CPU_CLUSTERS("cpu_clusters", "Clusters", "Clock e temperatura de cada cluster"),
    SILICON("silicon", "Silício", "Margem do chip na referência", half = true),
    DNA("dna", "Silicon DNA", "Economia medida da curva", half = true),
    SHORTCUTS("shortcuts", "Atalhos", "Sweep, Avançado, Silício e log");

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
