package it.mareggio

import android.app.Activity
import android.app.PendingIntent
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
import android.hardware.GeomagneticField
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.view.ViewGroup
import android.widget.ScrollView
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import android.text.Spannable
import android.text.SpannableStringBuilder
import android.text.style.ForegroundColorSpan
import android.view.Gravity
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.wear.watchface.complications.data.ComplicationData
import androidx.wear.watchface.complications.data.ComplicationType
import androidx.wear.watchface.complications.data.NoDataComplicationData
import androidx.wear.watchface.complications.data.PlainComplicationText
import androidx.wear.watchface.complications.data.ShortTextComplicationData
import androidx.wear.watchface.complications.datasource.ComplicationRequest
import androidx.wear.watchface.complications.datasource.SuspendingComplicationDataSourceService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

// Riquadro a testo "prossima alta/bassa" sul quadrante. Toccandolo si apre la schermata con la curva.

class CurvaTestoService : SuspendingComplicationDataSourceService() {

    private fun costruisci(testo: String, titolo: String): ComplicationData {
        val intent = Intent(this, CurvaActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val pi = PendingIntent.getActivity(
            this, 0, intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return ShortTextComplicationData.Builder(
            PlainComplicationText.Builder(testo).build(),
            PlainComplicationText.Builder("Curva della marea").build()
        )
            .setTitle(PlainComplicationText.Builder(titolo).build())
            .setTapAction(pi)
            .build()
    }

    override fun getPreviewData(type: ComplicationType): ComplicationData? =
        if (type == ComplicationType.SHORT_TEXT) costruisci("18:20", "PROSSIMA ALTA") else null

    override suspend fun onComplicationRequest(request: ComplicationRequest): ComplicationData? {
        if (request.complicationType != ComplicationType.SHORT_TEXT) return NoDataComplicationData()
        val s = SnapshotRiquadri.ottieni(this) ?: return costruisci("--:--", "MAREA")
        val ora = System.currentTimeMillis()
        val prossimo = estremiPuliti(s.marea, ora - 4 * H1, 16).firstOrNull { it.t > ora }
            ?: return costruisci("--:--", "MAREA")
        return costruisci(hhmm(prossimo.t), if (prossimo.alta) "PROSSIMA ALTA" else "PROSSIMA BASSA")
    }
}

class CurvaActivity : Activity(), SensorEventListener {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private lateinit var bussola: BussolaView
    private lateinit var testoBussola: TextView
    private var sensori: SensorManager? = null
    private var sensoreRotta: Sensor? = null
    private var declinazione = 0f
    private var sx = 0.0
    private var sy = 0.0
    private var haRotta = false

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun sezione(colonna: LinearLayout, nome: String) {
        val t = TextView(this)
        t.text = nome
        t.setTextColor(Color.parseColor("#8FA9B0"))
        t.textSize = 13f
        t.typeface = Typeface.DEFAULT_BOLD
        t.gravity = Gravity.CENTER
        val lp = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
        lp.topMargin = dp(16)
        colonna.addView(t, lp)
    }

    private fun riga(colonna: LinearLayout, dimensione: Float): TextView {
        val t = TextView(this)
        t.setTextColor(Color.WHITE)
        t.textSize = dimensione
        t.gravity = Gravity.CENTER
        colonna.addView(t, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        return t
    }

    private fun immagine(colonna: LinearLayout): ImageView {
        val im = ImageView(this)
        im.adjustViewBounds = true
        im.scaleType = ImageView.ScaleType.FIT_CENTER
        val lp = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
        lp.topMargin = dp(6)
        lp.bottomMargin = dp(6)
        colonna.addView(im, lp)
        return im
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        val scroll = ScrollView(this)
        scroll.setBackgroundColor(Color.parseColor("#0A1A22"))
        scroll.isVerticalScrollBarEnabled = false
        val colonna = LinearLayout(this)
        colonna.orientation = LinearLayout.VERTICAL
        colonna.gravity = Gravity.CENTER_HORIZONTAL
        colonna.setPadding(dp(14), dp(34), dp(14), dp(60))
        scroll.addView(colonna, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        // marea
        sezione(colonna, "MAREA")
        val imgMarea = immagine(colonna)
        val orari = riga(colonna, 15f)
        orari.text = "Carico i dati..."
        val legenda = riga(colonna, 12f)
        run {
            val sb = SpannableStringBuilder()
            fun voce(nome: String, col: String) {
                val a = sb.length
                sb.append("● ")
                sb.setSpan(ForegroundColorSpan(Color.parseColor(col)), a, sb.length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
                sb.append(nome)
            }
            voce("spigola", "#A78BFA")
            sb.append("   ")
            voce("serra", "#F472B6")
            sb.append("   ")
            voce("calamaro", "#FB923C")
            legenda.text = sb
            legenda.setTextColor(Color.parseColor("#B8D4E0"))
        }

        // pressione
        sezione(colonna, "PRESSIONE - 24 ORE")
        val imgPress = immagine(colonna)
        val rigaPress = riga(colonna, 14f)
        val rigaPress2 = riga(colonna, 13f)
        rigaPress2.setTextColor(Color.parseColor("#B8D4E0"))

        // onda
        sezione(colonna, "ONDA - 24 ORE")
        val imgOnda = immagine(colonna)
        val rigaOnda = riga(colonna, 14f)
        val rigaOnda2 = riga(colonna, 13f)
        rigaOnda2.setTextColor(Color.parseColor("#B8D4E0"))

        // indice di pesca per specie
        sezione(colonna, "INDICE DI PESCA - 24 ORE")
        val imgIndice = immagine(colonna)
        val rigaIndice = riga(colonna, 13f)
        val righeSpecie = Array(3) { riga(colonna, 13f) }
        val rigaIndice3 = riga(colonna, 11f)
        rigaIndice3.setTextColor(Color.parseColor("#8FA9B0"))

        // bussola
        sezione(colonna, "BUSSOLA")
        bussola = BussolaView(this)
        val lpB = LinearLayout.LayoutParams(dp(150), dp(150))
        lpB.topMargin = dp(6)
        lpB.bottomMargin = dp(6)
        colonna.addView(bussola, lpB)
        testoBussola = riga(colonna, 13f)
        testoBussola.setTextColor(Color.parseColor("#B8D4E0"))

        setContentView(scroll)

        sensori = getSystemService(SENSOR_SERVICE) as SensorManager
        sensoreRotta = sensori?.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)

        scope.launch {
            val s = withContext(Dispatchers.IO) { SnapshotRiquadri.ottieni(this@CurvaActivity) }
            if (s == null) {
                orari.text = "Dati non disponibili"
                return@launch
            }
            val ora = System.currentTimeMillis()

            // marea
            val bmp = withContext(Dispatchers.Default) { disegnaCurva(s, 900, 260) }
            imgMarea.setImageBitmap(bmp)
            val prossimi = estremiPuliti(s.marea, ora - 4 * H1, 16).filter { it.t > ora }.take(4)
            val sb = SpannableStringBuilder()
            for ((i, e) in prossimi.withIndex()) {
                if (i == 2) sb.append("\n") else if (i > 0) sb.append("     ")
                val a = sb.length
                sb.append(if (e.alta) "↑ " else "↓ ").append(hhmm(e.t))
                val col = if (e.alta) "#FFB300" else "#00D8F0"
                sb.setSpan(ForegroundColorSpan(Color.parseColor(col)), a, sb.length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
            orari.text = if (prossimi.isEmpty()) "marea n.d." else sb

            // pressione
            val bp = disegnaSerieMini(s.pressione, ora, 900, 240, Color.parseColor("#FFB300"), "hPa", 0, 6.0, false)
            if (bp != null) imgPress.setImageBitmap(bp)
            val p0 = at(s.pressione, ora)
            val p3 = at(s.pressione, ora - 3 * H1)
            val p12 = at(s.pressione, ora + 12 * H1)
            if (p0 != null) {
                var t = numIt(p0, 0) + " hPa"
                if (p3 != null) {
                    val d = p0 - p3
                    val fr = if (d > 0.5) "↑" else if (d < -0.5) "↓" else "→"
                    t += "   " + fr + " " + numIt(kotlin.math.abs(d), 1) + " in 3 h"
                }
                rigaPress.text = t
            } else {
                rigaPress.text = "pressione n.d."
            }
            rigaPress2.text = if (p12 != null) "fra 12 h: " + numIt(p12, 0) + " hPa" else ""

            // onda
            val bo = disegnaSerieMini(s.onda, ora, 900, 240, Color.parseColor("#00D8F0"), "m", 1, 0.5, true)
            if (bo != null) imgOnda.setImageBitmap(bo)
            val o0 = at(s.onda, ora)
            rigaOnda.text = if (o0 != null) "ora " + numIt(o0, 1) + " m" else "onda n.d."
            var maxV = -1.0
            var maxT = ora
            for (k in 0..48) {
                val t = ora + k * H1 / 2
                val v = at(s.onda, t) ?: continue
                if (v > maxV) {
                    maxV = v
                    maxT = t
                }
            }
            rigaOnda2.text = if (maxV >= 0) "max " + numIt(maxV, 1) + " m alle " + hhmm(maxT) else ""

            // indice di pesca per specie
            val ser = withContext(Dispatchers.Default) {
                calcolaIndice(s.marea, s.onda, s.vento, s.pressione, s.lat, s.lon, ora - 3 * H1, ora + 24 * H1)
            }
            imgIndice.setImageBitmap(disegnaIndice(ser, ora, 900, 240))
            val sbi = SpannableStringBuilder("ora:  ")
            for (k in 0..2) {
                val vk = valoreIndice(ser, ora, k)
                if (k > 0) sbi.append("  ")
                val ai = sbi.length
                sbi.append(NOMI_SPECIE[k] + " " + (if (vk != null) numIt(vk, 0) else "-"))
                sbi.setSpan(ForegroundColorSpan(coloreSpecie(k)), ai, sbi.length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
                val pk = prossimoPicco(ser, ora, k)
                righeSpecie[k].setTextColor(coloreSpecie(k))
                righeSpecie[k].text = if (pk != null) {
                    NOMI_SPECIE[k] + ": picco alle " + hhmm(pk.t) + " (" + numIt(pk.valore, 0) + ")"
                } else {
                    NOMI_SPECIE[k] + ": n.d."
                }
            }
            rigaIndice.text = sbi
            rigaIndice3.text = "bande chiare: solunari (larga = maggiore, stretta = minore)"

            // bussola
            declinazione = GeomagneticField(s.lat.toFloat(), s.lon.toFloat(), 0f, System.currentTimeMillis()).declination
            bussola.ventoDa = s.ventoDir
            bussola.ondaDa = s.ondaDir
            val sbb = SpannableStringBuilder()
            val vd = s.ventoDir
            if (vd != null) {
                val a = sbb.length
                sbb.append("vento da " + nomeDirezione(vd))
                sbb.setSpan(ForegroundColorSpan(Color.parseColor("#9BE564")), a, sbb.length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
            val od = s.ondaDir
            if (od != null) {
                if (sbb.isNotEmpty()) sbb.append("   ")
                val a = sbb.length
                sbb.append("onda da " + nomeDirezione(od))
                sbb.setSpan(ForegroundColorSpan(Color.parseColor("#00D8F0")), a, sbb.length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
            if (sensoreRotta == null) {
                if (sbb.isNotEmpty()) sbb.append("\n")
                sbb.append("bussola non disponibile: nord in alto")
            }
            testoBussola.text = sbb
            bussola.invalidate()
        }
    }

    override fun onResume() {
        super.onResume()
        val sm = sensori
        val se = sensoreRotta
        if (sm != null && se != null) sm.registerListener(this, se, SensorManager.SENSOR_DELAY_UI)
    }

    override fun onPause() {
        sensori?.unregisterListener(this)
        super.onPause()
    }

    override fun onSensorChanged(event: SensorEvent) {
        val r = FloatArray(9)
        SensorManager.getRotationMatrixFromVector(r, event.values)
        val r2 = FloatArray(9)
        if (kotlin.math.abs(r[8]) < 0.5f) {
            // orologio quasi verticale: ruota il sistema di riferimento
            SensorManager.remapCoordinateSystem(r, SensorManager.AXIS_X, SensorManager.AXIS_Z, r2)
        } else {
            System.arraycopy(r, 0, r2, 0, 9)
        }
        val o = FloatArray(3)
        SensorManager.getOrientation(r2, o)
        val az = Math.toRadians(Math.toDegrees(o[0].toDouble()) + declinazione.toDouble())
        if (!haRotta) {
            sx = sin(az)
            sy = cos(az)
            haRotta = true
        } else {
            sx = 0.85 * sx + 0.15 * sin(az)
            sy = 0.85 * sy + 0.15 * cos(az)
        }
        var gradi = Math.toDegrees(atan2(sx, sy))
        if (gradi < 0) gradi += 360.0
        bussola.rotta = gradi.toFloat()
        bussola.invalidate()
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }
}
