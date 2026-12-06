package it.mareggio

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min

// Indice di pesca 0-100 su 24 ore, uguale per tutte le specie.
// NON e' una garanzia: e' una regola empirica che combina
//  - acqua in movimento (marea)          35%
//  - luce: alba e tramonto               25%
//  - periodi solunari (maggiori/minori)  30%
//  - stabilita' della pressione          10%
// I pesi sono un punto di partenza da tarare con l'esperienza.

class PuntoIndice(val t: Long, val valore: Double, val maggiore: Double, val minore: Double)

class SerieIndice(val punti: List<PuntoIndice>)

class PiccoIndice(val t: Long, val valore: Double)

private fun lim(x: Double, a: Double, b: Double): Double = max(a, min(b, x))

private fun camp(x: Double, centro: Double, larghezza: Double): Double {
    val z = (x - centro) / larghezza
    return exp(-z * z)
}

fun calcolaIndice(
    marea: Series?,
    pressione: Series?,
    lat: Double,
    lon: Double,
    da: Long,
    a: Long
): SerieIndice {
    val passo = 15 * 60_000L
    val tempi = ArrayList<Long>()
    var t = da
    while (t <= a) {
        tempi.add(t)
        t += passo
    }

    // acqua in movimento: variazione del livello su un'ora, normalizzata sul massimo della finestra
    val mov = DoubleArray(tempi.size)
    var maxMov = 0.0
    for (i in tempi.indices) {
        val h1 = at(marea, tempi[i] - 30 * 60_000L)
        val h2 = at(marea, tempi[i] + 30 * 60_000L)
        val v = if (h1 != null && h2 != null) abs(h2 - h1) else -1.0
        mov[i] = v
        if (v > maxMov) maxMov = v
    }

    val out = ArrayList<PuntoIndice>()
    for (i in tempi.indices) {
        val tt = tempi[i]
        val movN = if (mov[i] < 0 || maxMov <= 0.0) 0.5 else mov[i] / maxMov

        val alt = altezzaSole(tt, lat, lon)
        val crepuscolo = camp(alt, -2.0, 7.0)

        val luna = posizioneLuna(tt, lat, lon)
        val dHa = abs(luna.angoloOrario)
        val maggiore = camp(min(dHa, 180.0 - dHa) / 15.0, 0.0, 1.2)
        val minore = camp(luna.altezza, 0.0, 6.0)
        val solunare = max(maggiore, 0.6 * minore)

        // pressione stabile = 1; una variazione brusca (in salita o in discesa) abbassa il valore
        val p1 = at(pressione, tt)
        val p0 = at(pressione, tt - 3 * H1)
        val press = if (p1 != null && p0 != null) lim(1.0 - (abs(p1 - p0) - 1.0) / 5.0, 0.0, 1.0) else 0.5

        val v = 0.35 * movN + 0.25 * crepuscolo + 0.30 * solunare + 0.10 * press
        out.add(PuntoIndice(tt, 100.0 * v, maggiore, minore))
    }
    return SerieIndice(out)
}

fun valoreIndice(s: SerieIndice, t: Long): Double? {
    val p = s.punti
    if (p.size < 2 || t < p[0].t || t > p[p.size - 1].t) return null
    var i = 0
    while (i < p.size - 2 && p[i + 1].t <= t) i++
    val x = p[i]
    val y = p[i + 1]
    return x.valore + (y.valore - x.valore) * (t - x.t).toDouble() / (y.t - x.t).toDouble()
}

fun livelloIndice(v: Double): String = when {
    v >= 60.0 -> "ALTA"
    v >= 35.0 -> "MEDIA"
    else -> "BASSA"
}

fun coloreLivello(v: Double): Int = when {
    v >= 60.0 -> Color.parseColor("#9BE564")
    v >= 35.0 -> Color.parseColor("#FFB300")
    else -> Color.parseColor("#8FA9B0")
}

// Primo massimo locale da adesso in poi con valore almeno 55; se non c'e', il piu' alto della finestra.
fun prossimoPicco(s: SerieIndice, ora: Long): PiccoIndice? {
    val p = s.punti
    var migliore: PiccoIndice? = null
    for (i in 1 until p.size - 1) {
        if (p[i].t < ora) continue
        if (p[i].valore >= p[i - 1].valore && p[i].valore > p[i + 1].valore) {
            if (p[i].valore >= 55.0) return PiccoIndice(p[i].t, p[i].valore)
            val m = migliore
            if (m == null || p[i].valore > m.valore) migliore = PiccoIndice(p[i].t, p[i].valore)
        }
    }
    return migliore
}

// Curva dell'indice da 3 ore fa a 24 ore avanti, con le bande solunari dietro:
// banda larga = periodo maggiore, banda stretta = periodo minore.
fun disegnaIndice(ser: SerieIndice, ora: Long, w: Int, h: Int): Bitmap {
    val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
    val c = Canvas(bmp)
    val p = ser.punti
    if (p.size < 2) return bmp

    val da = ora - 3 * H1
    val a = ora + 24 * H1
    val left = 14f
    val right = w - 14f
    val top = 44f
    val bottom = h - 36f

    fun xOf(t: Long): Float = left + (t - da).toFloat() / (a - da).toFloat() * (right - left)
    fun yOf(v: Double): Float = bottom - (v / 100.0).toFloat() * (bottom - top)

    // bande solunari
    val pMagg = Paint(Paint.ANTI_ALIAS_FLAG)
    pMagg.style = Paint.Style.FILL
    pMagg.color = Color.WHITE
    pMagg.alpha = 60
    val pMin = Paint(Paint.ANTI_ALIAS_FLAG)
    pMin.style = Paint.Style.FILL
    pMin.color = Color.WHITE
    pMin.alpha = 32
    for (i in 0 until p.size - 1) {
        val x0 = xOf(p[i].t)
        val x1 = xOf(p[i + 1].t)
        if (p[i].maggiore >= 0.5) c.drawRect(x0, top - 6f, x1, bottom, pMagg)
        if (p[i].minore >= 0.5) c.drawRect(x0, top - 6f, x1, bottom, pMin)
    }

    // curva e area
    val viola = Color.parseColor("#B57BFF")
    val linea = Path()
    val area = Path()
    for (i in p.indices) {
        val px = xOf(p[i].t)
        val py = yOf(p[i].valore)
        if (i == 0) {
            linea.moveTo(px, py)
            area.moveTo(px, bottom)
            area.lineTo(px, py)
        } else {
            linea.lineTo(px, py)
            area.lineTo(px, py)
        }
    }
    area.lineTo(xOf(p[p.size - 1].t), bottom)
    area.close()

    val pArea = Paint(Paint.ANTI_ALIAS_FLAG)
    pArea.style = Paint.Style.FILL
    pArea.color = viola
    pArea.alpha = 70
    c.drawPath(area, pArea)

    val pLinea = Paint(Paint.ANTI_ALIAS_FLAG)
    pLinea.style = Paint.Style.STROKE
    pLinea.strokeWidth = 5f
    pLinea.color = viola
    c.drawPath(linea, pLinea)

    // picchi con l'orario
    val ambra = Color.parseColor("#FFB300")
    val pPicco = Paint(Paint.ANTI_ALIAS_FLAG)
    pPicco.style = Paint.Style.FILL
    pPicco.color = ambra
    val pEtichetta = Paint(Paint.ANTI_ALIAS_FLAG)
    pEtichetta.color = ambra
    pEtichetta.textSize = 22f
    pEtichetta.isFakeBoldText = true
    pEtichetta.textAlign = Paint.Align.CENTER
    for (i in 1 until p.size - 1) {
        val v = p[i].valore
        if (v >= 55.0 && v >= p[i - 1].valore && v > p[i + 1].valore) {
            val px = xOf(p[i].t)
            val py = yOf(v)
            c.drawCircle(px, py, 7f, pPicco)
            c.drawText(hhmm(p[i].t), px, max(py - 14f, 24f), pEtichetta)
        }
    }

    // riga dell'ora attuale
    val xo = xOf(ora)
    val pOra = Paint(Paint.ANTI_ALIAS_FLAG)
    pOra.style = Paint.Style.STROKE
    pOra.strokeWidth = 2.5f
    pOra.color = Color.WHITE
    pOra.pathEffect = DashPathEffect(floatArrayOf(8f, 6f), 0f)
    c.drawLine(xo, top - 6f, xo, bottom, pOra)
    val vo = valoreIndice(ser, ora)
    if (vo != null) {
        val pPunto = Paint(Paint.ANTI_ALIAS_FLAG)
        pPunto.style = Paint.Style.FILL
        pPunto.color = Color.WHITE
        c.drawCircle(xo, yOf(vo), 8f, pPunto)
    }

    // orari sull'asse, come nelle altre curve
    val pTesto = Paint(Paint.ANTI_ALIAS_FLAG)
    pTesto.textSize = 22f
    pTesto.color = Color.parseColor("#8FA9B0")
    pTesto.textAlign = Paint.Align.CENTER
    for (k in 0..4) {
        val t = ora + k * 6 * H1
        c.drawText(hhmm(t), xOf(t), h - 8f, pTesto)
    }
    return bmp
}

// Riquadro per il quadrante: orario del prossimo picco dell'indice di pesca.
class PiccoPescaService : RiquadroBase() {
    override fun anteprima(): Pair<String, String> = Pair("15:10", "PICCO PESCA")
    override fun valori(s: SnapshotRiquadri): Pair<String, String>? {
        val adesso = System.currentTimeMillis()
        val ser = calcolaIndice(s.marea, s.pressione, s.lat, s.lon, adesso - H1, adesso + 24 * H1)
        val pk = prossimoPicco(ser, adesso) ?: return null
        return Pair(hhmm(pk.t), "PICCO PESCA")
    }
}
