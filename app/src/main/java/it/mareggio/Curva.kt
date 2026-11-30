package it.mareggio

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.Icon
import androidx.wear.watchface.complications.data.ComplicationData
import androidx.wear.watchface.complications.data.ComplicationType
import androidx.wear.watchface.complications.data.NoDataComplicationData
import androidx.wear.watchface.complications.data.PhotoImageComplicationData
import androidx.wear.watchface.complications.data.PlainComplicationText
import androidx.wear.watchface.complications.data.SmallImage
import androidx.wear.watchface.complications.data.SmallImageComplicationData
import androidx.wear.watchface.complications.data.SmallImageType
import androidx.wear.watchface.complications.datasource.ComplicationRequest
import androidx.wear.watchface.complications.datasource.SuspendingComplicationDataSourceService
import kotlin.math.abs
import kotlin.math.sin

// Curva della marea con alte/basse, ora attuale e icone dei pesci nei momenti migliori.
// Viene disegnata come immagine (360 x 104 unita') e mostrata dal quadrante.

private val C_ORO = Color.parseColor("#FFB300")
private val C_CIANO = Color.parseColor("#00D8F0")
private val C_CURVA = Color.parseColor("#4FC3E6")
private val C_AREA = Color.parseColor("#143A4A")
private val C_SFONDO = Color.parseColor("#0A1A22")
private val C_GRIGIO = Color.parseColor("#8FA9B0")

private fun cTesto(sz: Float, col: Int, bold: Boolean = false): Paint =
    Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = sz
        color = col
        typeface = if (bold) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
        textAlign = Paint.Align.CENTER
    }

private fun cTratto(w: Float, col: Int): Paint =
    Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = w
        color = col
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }

private fun cPieno(col: Int): Paint =
    Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = col
    }

private fun cPoligono(vararg v: Float): Path {
    val p = Path()
    var i = 0
    while (i + 1 < v.size) {
        if (i == 0) p.moveTo(v[0], v[1]) else p.lineTo(v[i], v[i + 1])
        i += 2
    }
    p.close()
    return p
}

private fun cPesce(c: Canvas, cx: Float, cy: Float, s: Specie, col: Int) {
    c.save()
    c.translate(cx, cy)
    val p = cPieno(col)
    val occhio = cPieno(C_SFONDO)
    when (s) {
        Specie.SPIGOLA -> {
            c.drawOval(RectF(-12f, -5f, 6f, 5f), p)
            c.drawPath(cPoligono(5f, 0f, 12f, -5f, 12f, 5f), p)
            c.drawPath(cPoligono(-7f, -4f, -3f, -8f, 1f, -4f), p)
            c.drawCircle(-8f, -1f, 1.1f, occhio)
        }
        Specie.SERRA -> {
            c.drawOval(RectF(-13f, -3.8f, 7f, 3.8f), p)
            c.drawPath(cPoligono(6f, 0f, 13f, -5f, 10f, 0f, 13f, 5f), p)
            c.drawPath(cPoligono(-5f, -3f, -1f, -6.5f, 3f, -3f), p)
            c.drawCircle(-9f, -0.8f, 1.1f, occhio)
        }
        Specie.CALAMARO -> {
            val mantello = Path().apply {
                moveTo(13f, 0f)
                cubicTo(8f, -5f, 2f, -5f, -3f, -3f)
                lineTo(-3f, 3f)
                cubicTo(2f, 5f, 8f, 5f, 13f, 0f)
                close()
            }
            c.drawPath(mantello, p)
            c.drawPath(cPoligono(13f, 0f, 8f, -6f, 7f, 0f, 8f, 6f), p)
            val t = cTratto(1.3f, col)
            c.drawLine(-3f, -2f, -10f, -3.5f, t)
            c.drawLine(-3f, 0f, -12f, 0f, t)
            c.drawLine(-3f, 2f, -10f, 3.5f, t)
            c.drawCircle(1f, -1.5f, 1f, occhio)
        }
    }
    c.restore()
}

// Alte e basse "pulite": se due estremi dello stesso tipo sono consecutivi (tratto piatto o dati
// a passo orario) ne tiene uno solo: il piu' estremo, o il punto medio se i valori sono quasi uguali.
fun estremiPuliti(marea: Series?, da: Long, n: Int): List<Estremo> {
    val out = ArrayList<Estremo>()
    for (e in tideExtremes(marea, da, n)) {
        val ult = out.lastOrNull()
        if (ult != null && ult.alta == e.alta) {
            val uguali = abs(e.v - ult.v) < 0.015
            out[out.size - 1] = when {
                uguali -> Estremo(e.alta, (ult.t + e.t) / 2, e.v)
                e.alta && e.v > ult.v -> e
                !e.alta && e.v < ult.v -> e
                else -> ult
            }
        } else out.add(e)
    }
    return out
}

fun disegnaCurva(s: SnapshotRiquadri, w: Int, h: Int): Bitmap {
    val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
    val c = Canvas(bmp)
    val k = w / 360f
    c.scale(k, k)

    val ora = System.currentTimeMillis()
    val inizio = ora - 4 * H1
    val fine = ora + 10 * H1
    val passo = 15 * 60_000L
    val xs = 14f
    val xe = 346f
    val yAlto = 40f
    val yBasso = 80f
    val base = 96f

    val punti = ArrayList<Pair<Long, Double?>>()
    var t = inizio
    while (t <= fine) {
        punti.add(Pair(t, at(s.marea, t)))
        t += passo
    }
    val vals = punti.mapNotNull { it.second }
    if (vals.isEmpty()) {
        c.drawText("marea n.d.", 180f, 56f, cTesto(14f, C_GRIGIO))
        return bmp
    }
    val mn = vals.min()
    val mx = vals.max()
    val span = if (mx - mn < 0.02) 0.02 else mx - mn
    fun x(tt: Long): Float = xs + (xe - xs) * (tt - inizio).toFloat() / (fine - inizio).toFloat()
    fun y(v: Double): Float = yBasso - ((v - mn) / span * (yBasso - yAlto)).toFloat()

    val linea = Path()
    var primo = true
    var xPrimo = xs
    var xUltimo = xs
    for (p in punti) {
        val v = p.second ?: continue
        val qx = x(p.first)
        val qy = y(v)
        if (primo) {
            linea.moveTo(qx, qy)
            xPrimo = qx
            primo = false
        } else linea.lineTo(qx, qy)
        xUltimo = qx
    }
    val riempi = Path(linea)
    riempi.lineTo(xUltimo, base)
    riempi.lineTo(xPrimo, base)
    riempi.close()
    c.drawPath(riempi, cPieno(C_AREA))
    c.drawPath(linea, cTratto(2.4f, C_CURVA))

    // alte e basse con orario
    val estremi = estremiPuliti(s.marea, inizio, 16).filter { it.t in inizio..fine }
    val xAlte = ArrayList<Float>()
    for (e in estremi) {
        val ex = x(e.t)
        val ey = y(e.v)
        if (e.alta) {
            xAlte.add(ex)
            c.drawCircle(ex, ey, 5f, cPieno(C_ORO))
            c.drawText(hhmm(e.t), ex, ey - 9f, cTesto(11f, C_ORO, true))
        } else {
            c.drawCircle(ex, ey, 5f, cPieno(C_CIANO))
            c.drawText(hhmm(e.t), ex, ey + 17f, cTesto(11f, C_CIANO, true))
        }
    }

    // adesso
    val nx = x(ora)
    val liv = at(s.marea, ora)
    val tratteggio = cTratto(1.2f, Color.WHITE).apply { pathEffect = DashPathEffect(floatArrayOf(3f, 3f), 0f) }
    c.drawLine(nx, 12f, nx, base, tratteggio)
    if (liv != null) c.drawCircle(nx, y(liv), 4.5f, cPieno(Color.WHITE))

    // pesci: momento migliore per ciascuna specie, da adesso in poi
    val momenti = migliori(s.marea, s.onda, s.vento, s.pressione, s.lat, s.lon, ora, fine)
        .sortedBy { it.t }
    val fxs = ArrayList<Float>()
    var ultimoX = -1000f
    for (mo in momenti) {
        var fx = x(mo.t)
        for (ax in xAlte) {
            if (abs(fx - ax) < 28f) fx = if (fx < ax) ax - 30f else ax + 30f
        }
        if (fx - ultimoX < 28f) fx = ultimoX + 28f
        if (fx < xs + 6f) fx = xs + 6f
        ultimoX = fx
        fxs.add(fx)
    }
    // se escono a destra, spingi tutti verso sinistra mantenendo la distanza
    for (i in fxs.indices.reversed()) {
        val maxOk = if (i == fxs.size - 1) xe - 6f else fxs[i + 1] - 28f
        if (fxs[i] > maxOk) fxs[i] = maxOk
    }
    for ((i, mo) in momenti.withIndex()) {
        val fx = fxs[i]
        val tt = inizio + ((fx - xs) / (xe - xs) * (fine - inizio)).toLong()
        val lv = at(s.marea, tt)
        val yc = if (lv != null) y(lv) else yBasso
        val fy = maxOf(yc - 20f, 14f)
        val col = when (mo.specie) {
            Specie.SPIGOLA -> Color.parseColor("#A78BFA")
            Specie.SERRA -> Color.parseColor("#F472B6")
            Specie.CALAMARO -> Color.parseColor("#FB923C")
        }
        c.drawLine(fx, fy + 8f, fx, yc, cTratto(1.5f, col))
        cPesce(c, fx, fy, mo.specie, col)
    }
    return bmp
}

private fun anteprimaCurva(w: Int, h: Int): Bitmap {
    val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
    val c = Canvas(bmp)
    val k = w / 360f
    c.scale(k, k)
    val path = Path()
    for (i in 0..60) {
        val xx = 14f + i * 332f / 60f
        val yy = 60f - 20f * sin(i / 60.0 * 2.0 * Math.PI).toFloat()
        if (i == 0) path.moveTo(xx, yy) else path.lineTo(xx, yy)
    }
    c.drawPath(path, cTratto(2.4f, C_CURVA))
    cPesce(c, 120f, 30f, Specie.SPIGOLA, Color.parseColor("#A78BFA"))
    cPesce(c, 200f, 70f, Specie.SERRA, Color.parseColor("#F472B6"))
    cPesce(c, 280f, 30f, Specie.CALAMARO, Color.parseColor("#FB923C"))
    return bmp
}

class CurvaService : SuspendingComplicationDataSourceService() {

    private fun foto(b: Bitmap): ComplicationData =
        PhotoImageComplicationData.Builder(
            Icon.createWithBitmap(b),
            PlainComplicationText.Builder("Curva della marea").build()
        ).build()

    private fun piccola(b: Bitmap): ComplicationData =
        SmallImageComplicationData.Builder(
            SmallImage.Builder(Icon.createWithBitmap(b), SmallImageType.PHOTO).build(),
            PlainComplicationText.Builder("Curva della marea").build()
        ).build()

    private fun crea(type: ComplicationType, b: Bitmap): ComplicationData? = when (type) {
        ComplicationType.SMALL_IMAGE -> piccola(b)
        ComplicationType.PHOTO_IMAGE -> foto(b)
        else -> null
    }

    override fun getPreviewData(type: ComplicationType): ComplicationData? =
        crea(type, anteprimaCurva(480, 139))

    override suspend fun onComplicationRequest(request: ComplicationRequest): ComplicationData? {
        val t = request.complicationType
        if (t != ComplicationType.SMALL_IMAGE && t != ComplicationType.PHOTO_IMAGE) return NoDataComplicationData()
        val s = SnapshotRiquadri.ottieni(this) ?: return NoDataComplicationData()
        return crea(t, disegnaCurva(s, 480, 139)) ?: NoDataComplicationData()
    }
}
