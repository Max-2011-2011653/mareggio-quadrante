package it.mareggio

import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min

// Momenti di pesca stimati con una regola empirica.
// NON e' una garanzia: combina acqua in movimento (marea), luce (alba/tramonto/notte),
// periodi solunari, mare e vento, pressione. I pesi sono un punto di partenza da tarare
// con l'esperienza (diario delle uscite).

enum class Specie { SPIGOLA, SERRA, CALAMARO }

class Momento(val specie: Specie, val t: Long, val punteggio: Double)

private fun limita(x: Double, a: Double, b: Double): Double = max(a, min(b, x))

private fun campana(x: Double, centro: Double, larghezza: Double): Double {
    val z = (x - centro) / larghezza
    return exp(-z * z)
}

fun migliori(
    marea: Series?,
    onda: Series?,
    vento: Series?,
    pressione: Series?,
    lat: Double,
    lon: Double,
    da: Long,
    a: Long
): List<Momento> {
    val passo = 15 * 60_000L
    val tempi = ArrayList<Long>()
    var t = da
    while (t <= a) {
        tempi.add(t)
        t += passo
    }
    if (tempi.isEmpty()) return emptyList()

    // acqua in movimento: variazione del livello su un'ora
    val mov = DoubleArray(tempi.size)
    var maxMov = 0.0
    for (i in tempi.indices) {
        val h1 = at(marea, tempi[i] - 30 * 60_000L)
        val h2 = at(marea, tempi[i] + 30 * 60_000L)
        val v = if (h1 != null && h2 != null) abs(h2 - h1) else -1.0
        mov[i] = v
        if (v > maxMov) maxMov = v
    }

    var bSp = -1.0
    var tSp = da
    var bSe = -1.0
    var tSe = da
    var bCa = -1.0
    var tCa = da

    for (i in tempi.indices) {
        val tt = tempi[i]
        val movN = if (mov[i] < 0 || maxMov <= 0.0) 0.5 else mov[i] / maxMov

        val alt = altezzaSole(tt, lat, lon)
        val crepuscolo = campana(alt, -2.0, 7.0)
        val notte = limita((-alt - 3.0) / 6.0, 0.0, 1.0)

        val luna = posizioneLuna(tt, lat, lon)
        val dHa = abs(luna.angoloOrario)
        val maggiore = campana(min(dHa, 180.0 - dHa) / 15.0, 0.0, 1.2)
        val minore = campana(luna.altezza, 0.0, 6.0)
        val solunare = max(maggiore, 0.6 * minore)

        val h = at(onda, tt)
        val ondaSp = if (h == null) 0.6 else 0.2 + 0.8 * campana(h, 1.0, 0.7)
        val ondaSe = if (h == null) 0.6 else 0.2 + 0.8 * campana(h, 1.2, 0.9)
        val calmoOnda = if (h == null) 0.5 else limita((1.5 - h) / 1.0, 0.0, 1.0)
        val w = at(vento, tt)
        val calmoVento = if (w == null) 0.5 else limita((25.0 - w) / 13.0, 0.0, 1.0)
        val calmo = 0.6 * calmoOnda + 0.4 * calmoVento

        val p1 = at(pressione, tt)
        val p0 = at(pressione, tt - 3 * H1)
        val press = if (p1 != null && p0 != null) 0.5 + limita(-(p1 - p0) / 4.0, -0.5, 0.5) else 0.5

        val sp = 0.30 * movN + 0.30 * crepuscolo + 0.20 * solunare + 0.15 * ondaSp + 0.05 * press
        val se = 0.30 * movN + 0.30 * crepuscolo + 0.20 * solunare + 0.10 * ondaSe + 0.10 * press
        val ca = 0.20 * movN + 0.15 * crepuscolo + 0.25 * notte + 0.20 * solunare + 0.20 * calmo

        if (sp > bSp) { bSp = sp; tSp = tt }
        if (se > bSe) { bSe = se; tSe = tt }
        if (ca > bCa) { bCa = ca; tCa = tt }
    }

    return listOf(
        Momento(Specie.SPIGOLA, tSp, bSp),
        Momento(Specie.SERRA, tSe, bSe),
        Momento(Specie.CALAMARO, tCa, bCa)
    )
}
