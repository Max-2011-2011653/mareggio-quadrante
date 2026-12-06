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

// Indice di pesca 0-100 su 24 ore, uno per specie (spigola, serra, calamaro).
// Usa le stesse formule delle icone dei pesci sulla curva della marea (Pesca.kt).
// NON e' una garanzia: e' una regola empirica da tarare con l'esperienza delle uscite.

class PuntoIndice(val t: Long, val v: DoubleArray, val maggiore: Double, val minore: Double)

class SerieIndice(val punti: List<PuntoIndice>)

class PiccoIndice(val t: Long, val valore: Double)

val NOMI_SPECIE = arrayOf("spigola", "serra", "calamaro")

fun coloreSpecie(k: Int): Int = when (k) {
    0 -> Color.parseColor("#A78BFA")
    1 -> Color.parseColor("#F472B6")
    else -> Color.parseColor("#FB923C")
}

private fun lim(x: Double, a: Double, b: Double): Double = max(a, min(b, x))

private fun camp(x: Double, centro: Double, larghezza: Double): Double {
    val z = (x - centro) / larghezza
    return exp(-z * z)
}

fun calcolaIndice(
    marea: Series?,
    onda: Series?,
    vento: Series?,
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
        val notte = lim((-alt - 3.0) / 6.0, 0.0, 1.0)

        val luna = posizioneLuna(tt, lat, lon)
        val dHa = abs(luna.angoloOrario)
        val maggiore = camp(min(dHa, 180.0 - dHa) / 15.0, 0.0, 1.2)
        val minore = camp(luna.altezza, 0.0, 6.0)
        val solunare = max(maggiore, 0.6 * minore)

        val h = at(onda, tt)
        val ondaSp = if (h == null) 0.6 else 0.2 + 0.8 * camp(h, 1.0, 0.7)
        val ondaSe = if (h == null) 0.6 else 0.2 + 0.8 * camp(h, 1.2, 0.9)
        val calmoOnda = if (h == null) 0.5 else lim((1.5 - h) / 1.0, 0.0, 1.0)
        val w = at(vento, tt)
        val calmoVento = if (w == null) 0.5 else lim((25.0 - w) / 13.0, 0.0, 1.0)
        val calmo = 0.6 * calmoOnda + 0.4 * calmoVento

        val p1 = at(pressione, tt)
        val p0 = at(pressione, tt - 3 * H1)
        val press = if (p1 != null && p0 != null) 0.5 + lim(-(p1 - p0) / 4.0, -0.5, 0.5) else 0.5

        val sp = 0.30 * movN + 0.30 * crepuscolo + 0.20 * solunare + 0.15 * ondaSp + 0.05 * press
        val se = 0.30 * movN + 0.30 * crepuscolo + 0.20 * solunare + 0.10 * ondaSe + 0.10 * press
        val ca = 0.20 * movN + 0.15 * crepuscolo + 0.25 * notte + 0.20 * solunare + 0.20 * calmo

        out.add(PuntoIndice(tt, doubleArrayOf(100.0 * sp, 100.0 * se, 100.0 * ca), maggiore, minore))
    }
    return SerieIndice(out)
}

fun valoreIndice(s: SerieIndice, t: Long, k: Int): Double? {
    val p = s.punti
    if (p.size < 2 || t < p[0].t || t > p[p.size - 1].t) return null
    var i = 0
    while (i < p.size - 2 && p[i + 1].t <= t) i++
    val x = p[i]
    val y = p[i + 1]
    return x.v[k] + (y.v[k] - x.v[k]) * (t - x.t).toDouble() / (y.t - x.t).toDouble()
}

// Primo massimo locale da adesso in poi con valore almeno 55; se non c'e', il piu' alto della finestra.
fun prossimoPicco(s: SerieIndice, ora: Long, k: Int): PiccoIndice? {
    val p = s.punti
    var migliore: PiccoIndice? = null
    for (i in 1 until p.size - 1) {
        if (p[i].t < ora) continue
        val v = p[i].v[k]
        if (v >= p[i - 1].v[k] && v > p[i + 1].v[k]) {
            if (v >= 55.0) return PiccoIndice(p[i].t, v)
            val m = migliore
            if (m == null || v > m.valore) migliore = PiccoIndice(p[i].t, v)
        }
    }
    return migliore
}

// Tre curve (una per specie) da 3 ore fa a 24 ore avanti, con le bande solunari dietro:
// banda larga = periodo maggiore, banda stretta = periodo minore. I pallini sono i picchi.
fun disegnaIndice(ser: SerieIndice, ora: Long, w: Int, h: Int): Bitmap {
    val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
    val c = Canvas(bmp)
    val p = ser.punti
    if (p.size < 2) return bmp

    val da = ora - 3 * H1
    val a = ora + 24 * H1
    val left = 14f
    val right = w - 14f
    val top = 30f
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

    // una curva per specie
    for (k in 0..2) {
        val linea = Path()
        for (i in p.indices) {
            val px = xOf(p[i].t)
            val py = yOf(p[i].v[k])
            if (i == 0) linea.moveTo(px, py) else linea.lineTo(px, py)
        }
        val pLinea = Paint(Paint.ANTI_ALIAS_FLAG)
        pLinea.style = Paint.Style.STROKE
        pLinea.strokeWidth = 4f
        pLinea.strokeJoin = Paint.Join.ROUND
        pLinea.color = coloreSpecie(k)
        c.drawPath(linea, pLinea)

        // picchi
        val pPicco = Paint(Paint.ANTI_ALIAS_FLAG)
        pPicco.style = Paint.Style.FILL
        pPicco.color = coloreSpecie(k)
        for (i in 1 until p.size - 1) {
            val v = p[i].v[k]
            if (v >= 55.0 && v >= p[i - 1].v[k] && v > p[i + 1].v[k]) {
                c.drawCircle(xOf(p[i].t), yOf(v), 8f, pPicco)
            }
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
    val pPunto = Paint(Paint.ANTI_ALIAS_FLAG)
    pPunto.style = Paint.Style.FILL
    for (k in 0..2) {
        val vo = valoreIndice(ser, ora, k) ?: continue
        pPunto.color = coloreSpecie(k)
        c.drawCircle(xo, yOf(vo), 7f, pPunto)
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

// Riquadri per il quadrante: orario del prossimo picco di una specie.
abstract class PiccoSpecieService(private val k: Int) : RiquadroBase() {
    private fun titolo(): String = "PICCO " + NOMI_SPECIE[k].uppercase()

    override fun anteprima(): Pair<String, String> = Pair("16:35", titolo())

    override fun valori(s: SnapshotRiquadri): Pair<String, String>? {
        val adesso = System.currentTimeMillis()
        val ser = calcolaIndice(s.marea, s.onda, s.vento, s.pressione, s.lat, s.lon, adesso - H1, adesso + 24 * H1)
        val pk = prossimoPicco(ser, adesso, k) ?: return null
        return Pair(hhmm(pk.t), titolo())
    }
}

class PiccoSpigolaService : PiccoSpecieService(0)

class PiccoSerraService : PiccoSpecieService(1)

class PiccoCalamaroService : PiccoSpecieService(2)
