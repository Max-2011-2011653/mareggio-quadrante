package it.mareggio.face

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.text.format.DateFormat
import android.view.SurfaceHolder
import androidx.compose.ui.graphics.toArgb
import androidx.wear.watchface.CanvasType
import androidx.wear.watchface.DrawMode
import androidx.wear.watchface.Renderer
import androidx.wear.watchface.WatchState
import androidx.wear.watchface.style.CurrentUserStyleRepository
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority
import com.google.android.gms.tasks.CancellationTokenSource
import it.mareggio.EventiLuna
import it.mareggio.H1
import it.mareggio.SPOT_FISSO
import it.mareggio.Series
import it.mareggio.Specie
import it.mareggio.Spot
import it.mareggio.at
import it.mareggio.eventiLuna
import it.mareggio.hhmm
import it.mareggio.inizioGiorno
import it.mareggio.loadAll
import it.mareggio.migliori
import it.mareggio.nearest
import it.mareggio.parseTime
import it.mareggio.series
import it.mareggio.tempColor
import it.mareggio.tideExtremes
import it.mareggio.waveColor
import it.mareggio.windColor
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.time.LocalDate
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.coroutines.resume
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

// Lunghezza media del passo (metri): modificala per tarare i km sul tuo passo
private const val LUNGHEZZA_PASSO_M = 0.75

// Ogni quanto aggiornare i dati online mentre l'orologio e' acceso
private const val AGGIORNA_OGNI_MS = 10 * 60_000L

// Dati gia' pronti per il disegno (calcolati quando arrivano da Open-Meteo)
private class Modello(
    val cur: JSONObject?,
    val tide: Series?,
    val windSpeed: Series?,
    val windDir: Series?,
    val wave: Series?,
    val waveDir: Series?,
    val pressure: Series?,
    val sunrise: Long?,
    val sunset: Long?,
    val codice: Int?,
    val giorno: Boolean,
    val lat: Double,
    val lon: Double,
    val gps: Boolean,
    val luna: EventiLuna
)

private fun JSONObject?.n(key: String): Double? =
    if (this == null || isNull(key)) null else optDouble(key)

class MareggioRenderer(
    private val ctx: Context,
    surfaceHolder: SurfaceHolder,
    watchState: WatchState,
    currentUserStyleRepository: CurrentUserStyleRepository
) : Renderer.CanvasRenderer(
    surfaceHolder,
    currentUserStyleRepository,
    watchState,
    CanvasType.HARDWARE,
    60_000L,
    false
) {
    private val stato = watchState
    private val scope = CoroutineScope(Dispatchers.Main.immediate + SupervisorJob())
    private val mutex = Mutex()
    private var modello: Modello? = null
    private var ultimoSpot: Spot? = null
    private var provato = false
    private var ultimoAgg = 0L
    private var visibile = false

    // sensori
    private val sm = ctx.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private val prefs = ctx.getSharedPreferences("mareggio", Context.MODE_PRIVATE)
    private var bpm = 0
    private var passi = -1L
    private var hrAttivo = false
    private var stepAttivo = false

    private val sfondo = Color.parseColor("#0A1A22")
    private val anello = Color.parseColor("#1D3A47")
    private val grigio = Color.parseColor("#8FA9B0")
    private val chiaro = Color.parseColor("#B8D4E0")
    private val oro = Color.parseColor("#FFB300")
    private val ciano = Color.parseColor("#00D8F0")
    private val curva = Color.parseColor("#4FC3E6")
    private val area = Color.parseColor("#143A4A")
    private val rosso = Color.parseColor("#FF4D6D")
    private val verdeAcqua = Color.parseColor("#5EEAD4")

    private val hrListener = object : SensorEventListener {
        override fun onSensorChanged(e: SensorEvent) {
            val v = e.values[0].toInt()
            if (v > 0 && v != bpm) {
                bpm = v
                invalidate()
            }
        }

        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
    }

    private val stepListener = object : SensorEventListener {
        override fun onSensorChanged(e: SensorEvent) {
            aggiornaPassi(e.values[0].toLong())
        }

        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
    }

    init {
        scope.launch {
            delay(500)
            combine(stato.isVisible, stato.isAmbient) { v, a -> Pair(v == true, a == true) }
                .collect { (vis, amb) ->
                    visibile = vis
                    applicaSensori(vis, amb)
                    if (vis) aggiornaSeServe()
                    invalidate()
                }
        }
        scope.launch {
            while (isActive) {
                delay(60_000L)
                if (visibile) aggiornaSeServe()
            }
        }
    }

    override fun onDestroy() {
        sm.unregisterListener(hrListener)
        sm.unregisterListener(stepListener)
        scope.cancel()
        super.onDestroy()
    }

    // ---------- sensori ----------

    private fun concesso(p: String): Boolean =
        ctx.checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED

    private fun applicaSensori(vis: Boolean, amb: Boolean) {
        // passi: contapassi hardware (consumo minimo), resta attivo
        if (!stepAttivo && concesso(Manifest.permission.ACTIVITY_RECOGNITION)) {
            val s = sm.getDefaultSensor(Sensor.TYPE_STEP_COUNTER)
            if (s != null) {
                stepAttivo = sm.registerListener(stepListener, s, SensorManager.SENSOR_DELAY_NORMAL, 5 * 60_000_000)
            }
        }
        // battito: solo a schermo acceso e non in ambient (per non scaricare la batteria)
        val vuole = vis && !amb
        if (vuole && !hrAttivo && concesso(Manifest.permission.BODY_SENSORS)) {
            val s = sm.getDefaultSensor(Sensor.TYPE_HEART_RATE)
            if (s != null) hrAttivo = sm.registerListener(hrListener, s, SensorManager.SENSOR_DELAY_NORMAL)
        } else if (!vuole && hrAttivo) {
            sm.unregisterListener(hrListener)
            hrAttivo = false
            bpm = 0
        }
    }

    // passi di oggi = passi del contapassi dal primo valore letto oggi (si azzera a mezzanotte)
    private fun aggiornaPassi(raw: Long) {
        val oggi = LocalDate.now().toString()
        var giorno = prefs.getString("giorno", "") ?: ""
        var base = prefs.getLong("base", raw)
        var acc = prefs.getLong("acc", 0L)
        val ultimo = prefs.getLong("ultimo", raw)
        if (giorno != oggi) {
            giorno = oggi
            base = raw
            acc = 0L
        } else if (raw < ultimo) {
            // il contapassi riparte da zero dopo un riavvio dell'orologio
            acc += ultimo - base
            base = 0L
        }
        prefs.edit()
            .putString("giorno", giorno)
            .putLong("base", base)
            .putLong("acc", acc)
            .putLong("ultimo", raw)
            .apply()
        val p = acc + (raw - base)
        if (p != passi) {
            passi = p
            invalidate()
        }
    }

    // ---------- dati ----------

    @SuppressLint("MissingPermission")
    private suspend fun cerca(priorita: Int, ms: Long): Spot? = withTimeoutOrNull(ms) {
        suspendCancellableCoroutine<Spot?> { c ->
            val cts = CancellationTokenSource()
            c.invokeOnCancellation { cts.cancel() }
            try {
                LocationServices.getFusedLocationProviderClient(ctx)
                    .getCurrentLocation(priorita, cts.token)
                    .addOnSuccessListener { l ->
                        if (c.isActive) {
                            c.resume(
                                if (l == null) null
                                else Spot(
                                    "GPS",
                                    Math.round(l.latitude * 1000) / 1000.0,
                                    Math.round(l.longitude * 1000) / 1000.0
                                )
                            )
                        }
                    }
                    .addOnFailureListener { if (c.isActive) c.resume(null) }
            } catch (e: Exception) {
                if (c.isActive) c.resume(null)
            }
        }
    }

    @SuppressLint("MissingPermission")
    private suspend fun ultimaNota(): Spot? = withTimeoutOrNull(5_000) {
        suspendCancellableCoroutine<Spot?> { c ->
            try {
                LocationServices.getFusedLocationProviderClient(ctx).lastLocation
                    .addOnSuccessListener { l ->
                        if (c.isActive) {
                            c.resume(
                                if (l == null) null
                                else Spot(
                                    "GPS",
                                    Math.round(l.latitude * 1000) / 1000.0,
                                    Math.round(l.longitude * 1000) / 1000.0
                                )
                            )
                        }
                    }
                    .addOnFailureListener { if (c.isActive) c.resume(null) }
            } catch (e: Exception) {
                if (c.isActive) c.resume(null)
            }
        }
    }

    // GPS in tempo reale: prima alta precisione, poi bilanciata, poi ultima posizione nota
    private suspend fun posizione(): Spot {
        val ha = concesso(Manifest.permission.ACCESS_FINE_LOCATION) ||
            concesso(Manifest.permission.ACCESS_COARSE_LOCATION)
        if (ha) {
            val s = cerca(Priority.PRIORITY_HIGH_ACCURACY, 20_000)
                ?: cerca(Priority.PRIORITY_BALANCED_POWER_ACCURACY, 10_000)
                ?: ultimaNota()
            if (s != null) ultimoSpot = s
        }
        return ultimoSpot ?: SPOT_FISSO
    }

    private fun aggiornaSeServe() {
        val ora = System.currentTimeMillis()
        if (ora - ultimoAgg < AGGIORNA_OGNI_MS && modello != null) return
        scope.launch {
            mutex.withLock {
                val adesso = System.currentTimeMillis()
                if (adesso - ultimoAgg < AGGIORNA_OGNI_MS && modello != null) return@withLock
                val ok = aggiorna()
                val fine = System.currentTimeMillis()
                // se fallisce riprova tra 2 minuti
                ultimoAgg = if (ok) fine else fine - AGGIORNA_OGNI_MS + 2 * 60_000L
            }
        }
    }

    private suspend fun aggiorna(): Boolean {
        val spot = posizione()
        val d = loadAll(spot)
        provato = true
        if (d.vuoto) {
            invalidate()
            return false
        }
        val cur = d.f?.optJSONObject("current")
        val fh = d.f?.optJSONObject("hourly")
        val mh = d.m?.optJSONObject("hourly")
        val daily = d.fd?.optJSONObject("daily")
        val codice = cur.n("weather_code")?.toInt()
        val giorno = (cur.n("is_day") ?: 1.0) >= 0.5
        val luna = eventiLuna(inizioGiorno(System.currentTimeMillis()), spot.lat, spot.lng)
        modello = Modello(
            cur = cur,
            tide = series(mh, "sea_level_height_msl"),
            windSpeed = series(fh, "wind_speed_10m"),
            windDir = series(fh, "wind_direction_10m"),
            wave = series(mh, "wave_height"),
            waveDir = series(mh, "wave_direction"),
            pressure = series(fh, "pressure_msl"),
            sunrise = parseTime(daily?.optJSONArray("sunrise")?.optString(0)),
            sunset = parseTime(daily?.optJSONArray("sunset")?.optString(0)),
            codice = codice,
            giorno = giorno,
            lat = spot.lat,
            lon = spot.lng,
            gps = spot.nome == "GPS",
            luna = luna
        )
        invalidate()
        return !d.incompleto
    }

    // ---------- disegno ----------

    private fun pt(sz: Float, col: Int, bold: Boolean = false, al: Paint.Align = Paint.Align.CENTER): Paint =
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textSize = sz
            color = col
            typeface = if (bold) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
            textAlign = al
        }

    private fun tratto(w: Float, col: Int): Paint =
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = w
            color = col
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }

    private fun pieno(col: Int): Paint =
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = col
        }

    private fun triangolo(c: Canvas, cx: Float, cy: Float, size: Float, angolo: Float, col: Int) {
        val path = Path().apply {
            moveTo(0f, -size)
            lineTo(size * 0.7f, size * 0.6f)
            lineTo(-size * 0.7f, size * 0.6f)
            close()
        }
        c.save()
        c.translate(cx, cy)
        c.rotate(angolo)
        c.drawPath(path, pieno(col))
        c.restore()
    }

    private fun poligono(vararg v: Float): Path {
        val p = Path()
        var i = 0
        while (i + 1 < v.size) {
            if (i == 0) p.moveTo(v[0], v[1]) else p.lineTo(v[i], v[i + 1])
            i += 2
        }
        p.close()
        return p
    }

    // punto sul cerchio: 0 gradi = nord (in alto), senso orario
    private fun px(cx: Float, r: Float, a: Float): Float = cx + r * sin(Math.toRadians(a.toDouble())).toFloat()
    private fun py(cy: Float, r: Float, a: Float): Float = cy - r * cos(Math.toRadians(a.toDouble())).toFloat()

    private fun lunaIlluminata(ms: Long): Double {
        val jd = ms / 86_400_000.0 + 2440587.5
        val fase = (((jd - 2451550.1) / 29.530588853) % 1.0 + 1.0) % 1.0
        return (1 - cos(2 * PI * fase)) / 2
    }

    private fun lunaCresce(ms: Long): Boolean {
        val jd = ms / 86_400_000.0 + 2440587.5
        val fase = (((jd - 2451550.1) / 29.530588853) % 1.0 + 1.0) % 1.0
        return fase < 0.5
    }

    override fun render(canvas: Canvas, bounds: Rect, zonedDateTime: ZonedDateTime) {
        val ambient = renderParameters.drawMode == DrawMode.AMBIENT
        canvas.drawColor(if (ambient) Color.BLACK else sfondo)

        canvas.save()
        canvas.translate(bounds.left.toFloat(), bounds.top.toFloat())
        val s = bounds.width() / 450f
        canvas.scale(s, s)

        val loc = Locale.getDefault()
        val data = DateTimeFormatter.ofPattern("EEE d MMM", loc).format(zonedDateTime)
        val ora = DateTimeFormatter.ofPattern(if (DateFormat.is24HourFormat(ctx)) "HH:mm" else "h:mm", loc).format(zonedDateTime)

        if (ambient) {
            canvas.drawText(data, 225f, 170f, pt(24f, grigio))
            canvas.drawText(ora, 225f, 255f, pt(78f, Color.WHITE, true))
            canvas.restore()
            return
        }

        val now = zonedDateTime.toInstant().toEpochMilli()

        // anello esterno
        canvas.drawCircle(225f, 225f, 214f, tratto(3f, anello))

        // data e ora
        canvas.drawText(data, 225f, 46f, pt(21f, chiaro))
        canvas.drawText(ora, 225f, 112f, pt(66f, Color.WHITE, true))

        disegnaSensori(canvas)

        val m = modello
        if (m == null) {
            val msg = if (provato) "dati non disponibili" else "carico i dati..."
            canvas.drawText(msg, 225f, 250f, pt(20f, grigio))
            canvas.restore()
            return
        }

        if (!m.gps) canvas.drawText("posizione fissa", 225f, 26f, pt(12f, Color.parseColor("#FB923C")))

        disegnaAlto(canvas, m, now)
        disegnaMarea(canvas, m, now)
        disegnaBasso(canvas, m, now)

        canvas.restore()
    }

    // battito (sinistra) e km con passi (destra)
    private fun disegnaSensori(c: Canvas) {
        c.drawCircle(78f, 72f, 8f, pieno(rosso))
        c.drawText(if (bpm > 0) bpm.toString() else "--", 78f, 104f, pt(28f, Color.WHITE, true))
        c.drawText("bpm", 78f, 126f, pt(15f, grigio))

        c.drawCircle(364f, 72f, 8f, pieno(verdeAcqua))
        val km = if (passi >= 0) String.format(Locale.getDefault(), "%.1f", passi * LUNGHEZZA_PASSO_M / 1000.0) else "--"
        c.drawText(km, 364f, 104f, pt(28f, Color.WHITE, true))
        val sub = if (passi >= 0) "km \u00B7 " + passi + " passi" else "km \u00B7 -- passi"
        c.drawText(sub, 356f, 126f, pt(14f, grigio))
    }

    // meteo + temperatura + alba/tramonto (sinistra), luna + sorgere/tramonto (destra)
    private fun disegnaAlto(c: Canvas, m: Modello, now: Long) {
        val temp = m.cur.n("temperature_2m")

        iconaCielo(c, 64f, 150f, m.codice, m.giorno)
        val colT = if (temp != null) tempColor(temp).toArgb() else grigio
        c.drawText(
            if (temp != null) temp.roundToInt().toString() + "\u00B0" else "--",
            88f, 158f, pt(24f, colT, true, Paint.Align.LEFT)
        )
        val sole = if (m.sunrise != null && m.sunset != null)
            "\u2191" + hhmm(m.sunrise) + " \u2193" + hhmm(m.sunset)
        else "\u2191--:-- \u2193--:--"
        c.drawText(sole, 100f, 178f, pt(15f, Color.parseColor("#F2C94C")))

        // luna
        val illum = lunaIlluminata(now)
        val cresce = lunaCresce(now)
        val cx = 312f
        val cy = 150f
        val r = 10f
        c.drawCircle(cx, cy, r, pieno(Color.parseColor("#E8DFC0")))
        val spostamento = (2 * r * illum).toFloat()
        val sx = if (cresce) cx - spostamento else cx + spostamento
        c.save()
        c.clipRect(cx - r - 1f, cy - r - 1f, cx + r + 1f, cy + r + 1f)
        c.drawCircle(sx, cy, r, pieno(sfondo))
        c.restore()
        c.drawText(
            (illum * 100).roundToInt().toString() + "%",
            330f, 158f, pt(20f, Color.WHITE, false, Paint.Align.LEFT)
        )
        val sorge = m.luna.sorge?.let { hhmm(it) } ?: "--:--"
        val tramonta = m.luna.tramonta?.let { hhmm(it) } ?: "--:--"
        c.drawText("\u2191" + sorge + " \u2193" + tramonta, 352f, 178f, pt(15f, Color.parseColor("#E8DFC0")))
    }

    private fun nuvola(c: Canvas, cx: Float, cy: Float, col: Int) {
        val p = pieno(col)
        c.drawCircle(cx - 7f, cy + 2f, 6f, p)
        c.drawCircle(cx + 1f, cy - 3f, 8f, p)
        c.drawCircle(cx + 9f, cy + 3f, 5f, p)
        c.drawRect(cx - 7f, cy + 2f, cx + 9f, cy + 8f, p)
    }

    private fun disegnaSole(c: Canvas, cx: Float, cy: Float, r: Float) {
        val giallo = Color.parseColor("#FFD23F")
        c.drawCircle(cx, cy, r, pieno(giallo))
        val raggio = tratto(2f, giallo)
        for (i in 0 until 8) {
            val a = i * 45f
            c.drawLine(px(cx, r + 3f, a), py(cy, r + 3f, a), px(cx, r + 6f, a), py(cy, r + 6f, a), raggio)
        }
    }

    // icona del cielo in base al codice meteo WMO di Open-Meteo
    private fun iconaCielo(c: Canvas, cx: Float, cy: Float, codice: Int?, giorno: Boolean) {
        val bianca = Color.parseColor("#CFD8DC")
        val scura = Color.parseColor("#90A4AE")
        val blu = Color.parseColor("#4FC3F7")
        when (codice) {
            null -> {}
            0 -> if (giorno) disegnaSole(c, cx, cy, 7f) else {
                c.drawCircle(cx, cy, 8f, pieno(Color.parseColor("#E8DFC0")))
                c.drawCircle(cx + 4f, cy - 2f, 7f, pieno(sfondo))
            }
            1, 2 -> {
                if (giorno) disegnaSole(c, cx - 5f, cy - 5f, 5f)
                nuvola(c, cx + 2f, cy + 3f, bianca)
            }
            3 -> nuvola(c, cx, cy, scura)
            45, 48 -> {
                val l = tratto(2.5f, scura)
                c.drawLine(cx - 11f, cy - 5f, cx + 11f, cy - 5f, l)
                c.drawLine(cx - 11f, cy + 1f, cx + 11f, cy + 1f, l)
                c.drawLine(cx - 11f, cy + 7f, cx + 11f, cy + 7f, l)
            }
            in 51..67, in 80..82 -> {
                nuvola(c, cx, cy - 4f, scura)
                val g = tratto(2.5f, blu)
                c.drawLine(cx - 6f, cy + 8f, cx - 8f, cy + 14f, g)
                c.drawLine(cx + 1f, cy + 8f, cx - 1f, cy + 14f, g)
                c.drawLine(cx + 8f, cy + 8f, cx + 6f, cy + 14f, g)
            }
            in 71..77, 85, 86 -> {
                nuvola(c, cx, cy - 4f, scura)
                val p = pieno(Color.WHITE)
                c.drawCircle(cx - 6f, cy + 11f, 2f, p)
                c.drawCircle(cx + 1f, cy + 13f, 2f, p)
                c.drawCircle(cx + 8f, cy + 11f, 2f, p)
            }
            in 95..99 -> {
                nuvola(c, cx, cy - 4f, Color.parseColor("#78909C"))
                c.drawPath(poligono(cx + 2f, cy + 4f, cx - 5f, cy + 12f, cx, cy + 12f, cx - 3f, cy + 19f, cx + 7f, cy + 9f, cx + 2f, cy + 9f), pieno(Color.parseColor("#FFD23F")))
            }
            else -> nuvola(c, cx, cy, scura)
        }
    }

    // pesce stilizzato, rivolto a destra
    private fun pesce(c: Canvas, cx: Float, cy: Float, s: Specie, col: Int) {
        c.save()
        c.translate(cx, cy)
        c.scale(1.35f, 1.35f)
        val p = pieno(col)
        val occhio = pieno(sfondo)
        when (s) {
            Specie.SPIGOLA -> {
                c.drawOval(RectF(-12f, -5f, 6f, 5f), p)
                c.drawPath(poligono(5f, 0f, 12f, -5f, 12f, 5f), p)
                c.drawPath(poligono(-7f, -4f, -3f, -8f, 1f, -4f), p)
                c.drawCircle(-8f, -1f, 1.1f, occhio)
            }
            Specie.SERRA -> {
                c.drawOval(RectF(-13f, -3.8f, 7f, 3.8f), p)
                c.drawPath(poligono(6f, 0f, 13f, -5f, 10f, 0f, 13f, 5f), p)
                c.drawPath(poligono(-5f, -3f, -1f, -6.5f, 3f, -3f), p)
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
                c.drawPath(poligono(13f, 0f, 8f, -6f, 7f, 0f, 8f, 6f), p)
                val t = tratto(1.3f, col)
                c.drawLine(-3f, -2f, -10f, -3.5f, t)
                c.drawLine(-3f, 0f, -12f, 0f, t)
                c.drawLine(-3f, 2f, -10f, 3.5f, t)
                c.drawCircle(1f, -1.5f, 1f, occhio)
            }
        }
        c.restore()
    }

    // curva della marea con alte e basse + icone dei pesci nei momenti migliori
    private fun disegnaMarea(c: Canvas, m: Modello, now: Long) {
        val inizio = now - 4 * H1
        val fine = now + 10 * H1
        val passo = 15 * 60_000L
        val xs = 48f
        val xe = 402f
        val yAlto = 215f
        val yBasso = 285f
        val base = 303f

        val punti = ArrayList<Pair<Long, Double?>>()
        var t = inizio
        while (t <= fine) {
            punti.add(Pair(t, at(m.tide, t)))
            t += passo
        }
        val vals = punti.mapNotNull { it.second }
        if (vals.isEmpty()) {
            c.drawText("marea n.d.", 225f, 255f, pt(18f, grigio))
            return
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
        c.drawPath(riempi, pieno(area))
        c.drawPath(linea, tratto(4f, curva))

        // alte e basse
        val estremi = tideExtremes(m.tide, inizio, 8).filter { it.t in inizio..fine }
        val xAlte = ArrayList<Float>()
        for (e in estremi) {
            val ex = x(e.t)
            val ey = y(e.v)
            if (e.alta) {
                xAlte.add(ex)
                c.drawCircle(ex, ey, 9f, pieno(oro))
                c.drawText(hhmm(e.t), ex, ey - 16f, pt(17f, oro))
            } else {
                c.drawCircle(ex, ey, 9f, pieno(ciano))
                c.drawText(hhmm(e.t), ex, ey + 28f, pt(17f, ciano))
            }
        }

        // adesso
        val nx = x(now)
        val livello = at(m.tide, now)
        val tratteggio = tratto(2f, Color.WHITE).apply { pathEffect = DashPathEffect(floatArrayOf(6f, 6f), 0f) }
        c.drawLine(nx, 192f, nx, base, tratteggio)
        if (livello != null) c.drawCircle(nx, y(livello), 8f, pieno(Color.WHITE))

        // pesci: momento migliore (da adesso in poi) per ciascuna specie
        val momenti = migliori(m.tide, m.wave, m.windSpeed, m.pressure, m.lat, m.lon, now, fine)
            .sortedBy { it.t }
        var ultimoX = -1000f
        for (mo in momenti) {
            var fx = x(mo.t)
            for (ax in xAlte) {
                if (abs(fx - ax) < 34f) fx = if (fx < ax) ax - 36f else ax + 36f
            }
            if (fx - ultimoX < 32f) fx = ultimoX + 32f
            if (fx < xs + 6f) fx = xs + 6f
            if (fx > xe - 6f) fx = xe - 6f
            ultimoX = fx
            val tt = inizio + ((fx - xs) / (xe - xs) * (fine - inizio)).toLong()
            val lv = at(m.tide, tt)
            val yCurva = if (lv != null) y(lv) else yBasso
            val fy = yCurva - 26f
            val col = when (mo.specie) {
                Specie.SPIGOLA -> Color.parseColor("#A78BFA")
                Specie.SERRA -> Color.parseColor("#F472B6")
                Specie.CALAMARO -> Color.parseColor("#FB923C")
            }
            c.drawLine(fx, fy + 11f, fx, yCurva, tratto(2f, col))
            pesce(c, fx, fy, mo.specie, col)
        }
    }

    // vento, bussola, onda
    private fun disegnaBasso(c: Canvas, m: Modello, now: Long) {
        val cur = m.cur
        val kn = cur.n("wind_speed_10m") ?: at(m.windSpeed, now)
        val dv = cur.n("wind_direction_10m") ?: nearest(m.windDir, now)
        val onda = at(m.wave, now)
        val dOnda = nearest(m.waveDir, now)

        val colV = if (kn != null) windColor(kn).toArgb() else grigio
        val colO = if (onda != null) waveColor(onda).toArgb() else grigio

        // vento (sinistra)
        val vx = 140f
        val vy = 350f
        c.drawCircle(vx, vy, 34f, tratto(3f, anello))
        val lv = tratto(3f, colV)
        c.drawLine(vx - 16f, vy - 6f, vx + 8f, vy - 6f, lv)
        c.drawLine(vx - 16f, vy + 4f, vx + 14f, vy + 4f, lv)
        if (dv != null) {
            val a = ((dv + 180) % 360).toFloat()
            triangolo(c, px(vx, 34f, a), py(vy, 34f, a), 8f, a, colV)
        }
        c.drawText(if (kn != null) kn.roundToInt().toString() + " kn" else "--", vx, 402f, pt(22f, colV))

        // onda (destra)
        val ox = 310f
        val oy = 350f
        c.drawCircle(ox, oy, 34f, tratto(3f, anello))
        val sinus = Path()
        for (i in 0..32) {
            val xx = ox - 18f + i * 36f / 32f
            val yy = oy + 6f * sin(i / 32.0 * 4.0 * PI).toFloat()
            if (i == 0) sinus.moveTo(xx, yy) else sinus.lineTo(xx, yy)
        }
        c.drawPath(sinus, tratto(3f, colO))
        if (dOnda != null) {
            val a = ((dOnda + 180) % 360).toFloat()
            triangolo(c, px(ox, 34f, a), py(oy, 34f, a), 8f, a, colO)
        }
        c.drawText(
            if (onda != null) String.format(Locale.getDefault(), "%.1f m", onda) else "--",
            ox, 402f, pt(22f, colO)
        )

        // bussola (centro): N, ago, punti vento e onda
        val bx = 225f
        val by = 358f
        val br = 32f
        c.drawCircle(bx, by, br, tratto(3f, anello))
        c.drawText("N", bx, by - br + 18f, pt(14f, rosso, true))
        triangolo(c, bx, by - 2f, 11f, 0f, rosso)
        triangolo(c, bx, by + 6f, 8f, 180f, grigio)
        if (dv != null) c.drawCircle(px(bx, br, dv.toFloat()), py(by, br, dv.toFloat()), 5f, pieno(colV))
        if (dOnda != null) c.drawCircle(px(bx, br, dOnda.toFloat()), py(by, br, dOnda.toFloat()), 5f, pieno(colO))
    }

    override fun renderHighlightLayer(canvas: Canvas, bounds: Rect, zonedDateTime: ZonedDateTime) {
        // nessun elemento evidenziabile
    }
}
