package de.buendel.core

/**
 * Ein Gerät mit dem Arbeitsspeicher, den es hergibt, und dem, der gerade frei ist. [card] kommt von der Grafikkarte dazu.
 * [fast] sind PCs, sie rechnen um ein Vielfaches schneller.
 */
data class Slot(val id: String, val budget: Long, val fast: Boolean = false, val free: Long = budget, val card: Long = 0)

/** Welche Schichten ein Gerät übernimmt. [until] zählt nicht mehr mit. */
data class Share(val id: String, val from: Int, val until: Int, val output: Boolean, val bytes: Long) {
    val units: Int get() = until - from + if (output) 1 else 0
}

enum class Fit { TEAM, SPLIT, NO }

/** Eine Verteilung und wie viele Token das Modell damit überblickt. */
class Plan(val context: Int, val shares: List<Share>)

/** Verteilt ein Modell auf das Bündel. */
object Planner {
    /** So viele Token überblickt ein Modell mindestens. */
    const val CONTEXT = 8192

    /** Ist genug Speicher frei, werden es mehr. Agenten in Entwicklungsumgebungen brauchen schon für den Anfang über 10.000. */
    private val ROOMY = listOf(65536, 32768, 16384)
    private const val MB = 1024L * 1024

    /** Rechenpuffer, den jedes beteiligte Gerät zusätzlich braucht. */
    const val OVERHEAD = 400 * MB

    /** Reserve für den Gesprächsspeicher, solange die Datei noch nicht geladen ist. */
    private const val CACHE_GUESS = 500 * MB

    private fun usable(slot: Slot) = (slot.budget + slot.card - OVERHEAD).coerceAtLeast(0)

    fun fitsAlone(bytes: Long, slot: Slot) = bytes + CACHE_GUESS <= usable(slot)

    /** Schätzung vor dem Laden: passt auf jedes Gerät ganz, nur auf alle zusammen oder gar nicht. */
    fun fit(bytes: Long, slots: List<Slot>): Fit = when {
        slots.isNotEmpty() && slots.all { fitsAlone(bytes, it) } -> Fit.TEAM
        missing(bytes, slots) == 0L -> Fit.SPLIT
        else -> Fit.NO
    }

    /** Das größte Gedächtnis kostet eine Grafikkarte viel Platz. Es lohnt nur, wenn sie das Modell trotzdem ganz fasst. */
    private fun roomy(spec: ModelSpec, card: Long) =
        if (card == 0L || spec.bytes + spec.cache(ROOMY[0]) <= card) ROOMY else ROOMY.drop(1)

    /** Das größte Gedächtnis, mit dem das Modell noch in den freien Speicher dieses Geräts passt. */
    fun context(spec: ModelSpec, slot: Slot): Int =
        roomy(spec, slot.card).firstOrNull { spec.bytes + spec.cache(it) + OVERHEAD <= minOf(slot.budget, slot.free) + slot.card } ?: CONTEXT

    /** Verteilt das Modell mit so viel Gedächtnis wie möglich, aber nie auf mehr Geräte, als ohnehin nötig sind. */
    fun plan(spec: ModelSpec, layout: ModelLayout, slots: List<Slot>, even: Boolean): Plan? {
        val least = split(layout.with(spec.cache(CONTEXT)), slots, even) ?: return null
        val now = slots.map { it.copy(budget = minOf(it.budget, it.free)) }
        for (context in roomy(spec, slots.maxOf { it.card })) {
            val shares = split(layout.with(spec.cache(context)), now, even) ?: continue
            if (shares.count { it.units > 0 } <= least.count { it.units > 0 }) return Plan(context, shares)
        }
        return Plan(CONTEXT, least)
    }

    /** So viele der letzten Einheiten von [share] passen in den Platz auf der Grafikkarte. */
    fun onCard(layout: ModelLayout, share: Share, room: Long): Int {
        var left = room
        return (share.from until share.from + share.units).reversed().takeWhile { left -= weight(layout, it); left >= 0 }.size
    }

    /** Eine Schicht mit ihrem Teil des Gesprächsspeichers. Als letzte zählt die Ausgabe. */
    private fun weight(layout: ModelLayout, unit: Int) =
        if (unit < layout.blocks.size) layout.blocks[unit] + layout.cachePerBlock else layout.output

    fun missing(bytes: Long, slots: List<Slot>): Long =
        (bytes + CACHE_GUESS - slots.sumOf(::usable)).coerceAtLeast(0)

    /**
     * Teilt die Schichten der Reihe nach auf, der erste Eintrag in [slots] ist der Chef. Schnelle Geräte kommen
     * zuerst dran, die übrigen teilen sich den Rest im gleichen Verhältnis, damit keines am Anschlag läuft.
     * Mit [even] tragen alle gleich viel, soweit ihr Speicher reicht. Null, wenn es nicht passt.
     */
    fun split(layout: ModelLayout, slots: List<Slot>, even: Boolean = false): List<Share>? {
        val last = layout.blocks.size
        val caps = LongArray(slots.size) { i ->
            (usable(slots[i]) - if (i == 0) layout.input else 0).coerceAtLeast(0)
        }
        val weights = LongArray(last + 1) { weight(layout, it) }
        fun fill(fast: Double, others: Double) = place(weights, LongArray(caps.size) { i ->
            (caps[i] * if (slots[i].fast) fast else others).toLong()
        })
        val most = caps.max()
        val ends = when {
            even -> tightest { level -> place(weights, LongArray(caps.size) { minOf(caps[it], (most * level).toLong()) }) }
            else -> tightest { fill(it, 0.0) } ?: tightest { fill(1.0, it) }
        } ?: return null
        var from = 0
        return slots.mapIndexed { i, slot ->
            val units = from until ends[i]
            val bytes = units.sumOf { if (it < last) layout.blocks[it] else layout.output } + if (i == 0) layout.input else 0
            from = ends[i]
            Share(slot.id, minOf(units.first, last), minOf(ends[i], last), last in units, bytes)
        }
    }

    /** Sucht die kleinste Füllung zwischen 0 und 1, bei der noch alles hineinpasst. */
    private fun tightest(attempt: (Double) -> IntArray?): IntArray? {
        var best = attempt(1.0) ?: return null
        var low = 0.0
        var high = 1.0
        repeat(40) {
            val mid = (low + high) / 2
            val tighter = attempt(mid)
            if (tighter == null) low = mid else { high = mid; best = tighter }
        }
        return best
    }

    /** Füllt jedes Gerät bis zu seiner Grenze in [caps] und gibt pro Gerät das Ende seines Abschnitts zurück. */
    private fun place(weights: LongArray, caps: LongArray): IntArray? {
        val ends = IntArray(caps.size)
        var at = 0
        for (i in caps.indices) {
            var room = caps[i]
            while (at < weights.size && weights[at] <= room) room -= weights[at++]
            ends[i] = at
        }
        return ends.takeIf { at == weights.size }
    }
}
