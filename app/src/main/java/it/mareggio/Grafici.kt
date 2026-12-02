package it.mareggio

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.view.View
import java.util.Locale
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

fun numIt(v: Double, dec: Int): String = String.format(Locale.ITALY, "%." + dec + "f", v)

fun nomeDirezione(gradi: Double): String {
    val nomi = arrayOf("N", "NE", "E", "SE", "S", "SO", "O", "NO")
    val g = ((gradi % 360.0) + 360.0) % 360.0
    return nomi[((g + 22.5) / 45.0).toInt() % 8]
}

// Grafico piccolo di una serie oraria: da 3 ore fa a 24 ore avanti, con la riga dell'ora attuale.
fun disegnaSerieMini(
    serie: Series?, ora: Long, w: Int, h: Int, colore: Int,
    unita: String, dec: Int, rangeMinimo: Double, daZero: Boolean
): Bitmap? {
    if (serie == null) return null
    val da = ora - 3 * H1
    val a = ora + 24 * H1
    val tempi = ArrayList<Long>()
    val valori = ArrayList<Double>()
    for (i in 0..54) {
        val t = da + (a - da) * i / 54
        val v = at(serie, t) ?: continue
        tempi.add(t)
        valori.add(v)
    }
    if (valori.size < 2) return null
    val vmin = valori.minOrNull() ?: return null
    val vmax = valori.maxOrNull() ?: return null

    var lo = 0.0
    var hi = 1.0
    if (daZero) {
        lo = 0.0
        hi = max(vmax * 1.15, rangeMinimo)
    } else {
        lo = vmin
        hi = vmax
        if (hi - lo < rangeMinimo) {
            val mid = (hi + lo) / 2
            lo = mid - rangeMinimo / 2
            hi = mid + rangeMinimo / 2
        }
        val m = (hi - lo) * 0.08
        lo -= m
        hi += m
    }

    val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
    val c = Canvas(bmp)
    val left = 14f
    val right = w - 14f
    val top = 44f
    val bottom = h - 36f

    fun xOf(t: Long): Float = left + (t - da).toFloat() / (a - da).toFloat() * (right - left)
    fun yOf(v: Double): Float = bottom - ((v - lo) / (hi - lo)).toFloat() * (bottom - top)

    val linea = Path()
    val area = Path()
    for (i in tempi.indices) {
        val px = xOf(tempi[i])
        val py = yOf(valori[i])
        if (i == 0) {
            linea.moveTo(px, py)
            area.moveTo(px, bottom)
            area.lineTo(px, py)
        } else {
            linea.lineTo(px, py)
            area.lineTo(px, py)
        }
    }
    area.lineTo(xOf(tempi[tempi.size - 1]), bottom)
    area.close()

    val pArea = Paint(Paint.ANTI_ALIAS_FLAG)
    pArea.style = Paint.Style.FILL
    pArea.color = colore
    pArea.alpha = 70
    c.drawPath(area, pArea)

    val pLinea = Paint(Paint.ANTI_ALIAS_FLAG)
    pLinea.style = Paint.Style.STROKE
    pLinea.strokeWidth = 5f
    pLinea.color = colore
    c.drawPath(linea, pLinea)

    // riga dell'ora attuale
    val xo = xOf(ora)
    val pOra = Paint(Paint.ANTI_ALIAS_FLAG)
    pOra.style = Paint.Style.STROKE
    pOra.strokeWidth = 2.5f
    pOra.color = Color.WHITE
    pOra.pathEffect = DashPathEffect(floatArrayOf(8f, 6f), 0f)
    c.drawLine(xo, top - 6f, xo, bottom, pOra)
    val vo = at(serie, ora)
    if (vo != null) {
        val pPunto = Paint(Paint.ANTI_ALIAS_FLAG)
        pPunto.style = Paint.Style.FILL
        pPunto.color = Color.WHITE
        c.drawCircle(xo, yOf(vo), 8f, pPunto)
    }

    val pTesto = Paint(Paint.ANTI_ALIAS_FLAG)
    pTesto.color = Color.parseColor("#B8D4E0")
    pTesto.textSize = 28f
    pTesto.textAlign = Paint.Align.LEFT
    c.drawText(numIt(vmin, dec) + " - " + numIt(vmax, dec) + " " + unita, left, 30f, pTesto)

    pTesto.textSize = 22f
    pTesto.color = Color.parseColor("#8FA9B0")
    pTesto.textAlign = Paint.Align.CENTER
    for (k in 0..4) {
        val t = ora + k * 6 * H1
        c.drawText(hhmm(t), xOf(t), h - 8f, pTesto)
    }
    return bmp
}

// Bussola: il nord ruota con il polso; le frecce mostrano da dove arrivano vento e onda.
class BussolaView(ctx: Context) : View(ctx) {
    var rotta = 0f
    var ventoDa: Double? = null
    var ondaDa: Double? = null

    private val pCerchio = Paint(Paint.ANTI_ALIAS_FLAG)
    private val pTesto = Paint(Paint.ANTI_ALIAS_FLAG)
    private val pVento = Paint(Paint.ANTI_ALIAS_FLAG)
    private val pOnda = Paint(Paint.ANTI_ALIAS_FLAG)
    private val pNord = Paint(Paint.ANTI_ALIAS_FLAG)

    init {
        pCerchio.style = Paint.Style.STROKE
        pCerchio.strokeWidth = 4f
        pCerchio.color = Color.parseColor("#2A5568")
        pTesto.textAlign = Paint.Align.CENTER
        pVento.style = Paint.Style.STROKE
        pVento.strokeWidth = 7f
        pVento.strokeCap = Paint.Cap.ROUND
        pVento.color = Color.parseColor("#9BE564")
        pOnda.style = Paint.Style.STROKE
        pOnda.strokeWidth = 5f
        pOnda.strokeCap = Paint.Cap.ROUND
        pOnda.color = Color.parseColor("#00D8F0")
        pNord.style = Paint.Style.FILL
        pNord.color = Color.parseColor("#FF3B30")
    }

    private fun freccia(c: Canvas, cx: Float, cy: Float, r: Float, gradi: Double, p: Paint, lunga: Float) {
        val ang = Math.toRadians(gradi - rotta.toDouble())
        val sx = sin(ang).toFloat()
        val sy = -cos(ang).toFloat()
        // parte dal lato da cui arriva e punta verso il centro
        val x0 = cx + sx * r * lunga
        val y0 = cy + sy * r * lunga
        val x1 = cx + sx * r * 0.12f
        val y1 = cy + sy * r * 0.12f
        c.drawLine(x0, y0, x1, y1, p)
        val dx = x1 - x0
        val dy = y1 - y0
        val len = kotlin.math.sqrt(dx * dx + dy * dy)
        if (len > 1f) {
            val ux = dx / len
            val uy = dy / len
            val testa = r * 0.16f
            val cs = cos(0.5).toFloat()
            val sn = sin(0.5).toFloat()
            c.drawLine(x1, y1, x1 - testa * (ux * cs - uy * sn), y1 - testa * (uy * cs + ux * sn), p)
            c.drawLine(x1, y1, x1 - testa * (ux * cs + uy * sn), y1 - testa * (uy * cs - ux * sn), p)
        }
    }

    override fun onDraw(c: Canvas) {
        val cx = width / 2f
        val cy = height / 2f
        val r = min(cx, cy) - 6f
        c.drawCircle(cx, cy, r, pCerchio)

        pTesto.textSize = r * 0.24f
        val nomi = arrayOf("N", "E", "S", "O")
        for (i in 0..3) {
            val ang = Math.toRadians((i * 90 - rotta).toDouble())
            val tx = cx + sin(ang).toFloat() * r * 0.80f
            val ty = cy - cos(ang).toFloat() * r * 0.80f + pTesto.textSize / 3f
            pTesto.color = if (i == 0) Color.parseColor("#FF3B30") else Color.parseColor("#8FA9B0")
            pTesto.isFakeBoldText = (i == 0)
            c.drawText(nomi[i], tx, ty, pTesto)
        }

        val o = ondaDa
        if (o != null) freccia(c, cx, cy, r, o, pOnda, 0.58f)
        val v = ventoDa
        if (v != null) freccia(c, cx, cy, r, v, pVento, 0.50f)

        c.drawCircle(cx, cy, 6f, pNord)
    }
}
