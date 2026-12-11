package it.mareggio

import android.Manifest
import android.annotation.SuppressLint
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import androidx.wear.watchface.complications.data.ComplicationData
import androidx.wear.watchface.complications.data.ComplicationType
import androidx.wear.watchface.complications.data.NoDataComplicationData
import androidx.wear.watchface.complications.data.PlainComplicationText
import androidx.wear.watchface.complications.data.ShortTextComplicationData
import androidx.wear.watchface.complications.datasource.ComplicationDataSourceUpdateRequester
import androidx.wear.watchface.complications.datasource.ComplicationRequest
import androidx.wear.watchface.complications.datasource.SuspendingComplicationDataSourceService
import com.google.android.gms.location.LocationServices
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.util.Locale
import kotlin.coroutines.resume
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.roundToInt

// Riquadri dati per il quadrante: ogni servizio fornisce un testo e un sottotitolo.
// I dati si scaricano una volta sola ogni 4 minuti e sono condivisi tra tutti i riquadri.
// Se la rete non e' pronta (avvio/sblocco) si riprova da soli.

private fun JSONObject?.num(key: String): Double? =
    if (this == null || isNull(key)) null else optDouble(key)

fun illuminazioneLuna(ms: Long): Double {
    val jd = ms / 86_400_000.0 + 2440587.5
    val fase = (((jd - 2451550.1) / 29.530588853) % 1.0 + 1.0) % 1.0
    return (1 - cos(2 * PI * fase)) / 2
}

private fun punto(d: Double?): String {
    if (d == null) return "--"
    val n = (((d % 360.0) + 360.0) % 360.0)
    val nomi = arrayOf("N", "NE", "E", "SE", "S", "SO", "O", "NO")
    return nomi[((n + 22.5) / 45.0).toInt() % 8]
}

private fun cieloTesto(c: Int?): String = when (c) {
    null -> "--"
    0 -> "SERENO"
    1, 2 -> "VARIABILE"
    3 -> "COPERTO"
    45, 48 -> "NEBBIA"
    in 51..57 -> "PIOGGERELLA"
    in 61..67, in 80..82 -> "PIOGGIA"
    in 71..77, 85, 86 -> "NEVE"
    in 95..99 -> "TEMPORALE"
    else -> "NUVOLOSO"
}

private fun ora(ms: Long?): String = if (ms == null) "--:--" else hhmm(ms)

fun costruisciRiquadro(testo: String, titolo: String): ComplicationData =
    ShortTextComplicationData.Builder(
        PlainComplicationText.Builder(testo).build(),
        PlainComplicationText.Builder(titolo).build()
    ).setTitle(PlainComplicationText.Builder(titolo).build()).build()

class SnapshotRiquadri(
    val tempo: Long,
    val completo: Boolean,
    val temp: Double?,
    val codice: Int?,
    val ventoKn: Double?,
    val ventoDir: Double?,
    val ondaM: Double?,
    val ondaDir: Double?,
    val alba: Long?,
    val tramonto: Long?,
    val lunaPerc: Int,
    val lunaSorge: Long?,
    val lunaTramonta: Long?,
    val marea: Series?,
    val onda: Series?,
    val vento: Series?,
    val pressione: Series?,
    val lat: Double,
    val lon: Double
) {
    companion object {
        private var ultimo: SnapshotRiquadri? = null
        private val mutex = Mutex()

        // dati condivisi: 4 minuti se completi, 45 secondi se qualcosa e' mancato (riprova presto)
        suspend fun ottieni(ctx: Context): SnapshotRiquadri? = mutex.withLock {
            val u = ultimo
            val adesso = System.currentTimeMillis()
            val validita = if (u != null && u.completo) 4 * 60_000L else 45_000L
            if (u != null && adesso - u.tempo < validita) u
            else {
                // Subito dopo l'avvio o lo sblocco la rete puo' non essere pronta: se non c'e' ancora
                // nessun dato, riprova qualche volta (massimo 18 secondi in tutto).
                val n = withTimeoutOrNull(18_000L) {
                    var r = carica(ctx, u)
                    var i = 0
                    while (r == null && u == null && i < ATTESE_MS.size) {
                        delay(ATTESE_MS[i])
                        r = carica(ctx, u)
                        i++
                    }
                    r
                }
                if (n != null) {
                    ultimo = n
                    tentativiRiprova = 0
                } else if (u == null) {
                    programmaRiprova(ctx)
                }
                val risultato = n ?: u
                // dati mancanti o presi dalla copia salvata: il sistema ci richiama appena c'e' rete
                if (risultato == null || !risultato.completo) {
                    if (tentativiJob < 8) {
                        tentativiJob++
                        pianificaRiprovaRete(ctx)
                    }
                } else {
                    tentativiJob = 0
                }
                risultato
            }
        }

        private var tentativiJob = 0

        // posizione dell'ultimo scaricamento (o Bari) per i calcoli che non richiedono la rete
        fun posizioneNota(): Spot {
            val u = ultimo
            return if (u != null) Spot("GPS", u.lat, u.lon) else SPOT_FISSO
        }

        private val ATTESE_MS = longArrayOf(3_000L, 6_000L, 9_000L)
        private val riprovaScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        private var riprovaInCorso = false
        private var tentativiRiprova = 0

        // Se i dati non arrivano, chiede ai riquadri di aggiornarsi di nuovo dopo 30 secondi
        // (al massimo 6 volte; poi vale il normale aggiornamento ogni 5 minuti).
        private fun programmaRiprova(ctx: Context) {
            if (riprovaInCorso || tentativiRiprova >= 6) return
            riprovaInCorso = true
            tentativiRiprova++
            val app = ctx.applicationContext
            riprovaScope.launch {
                delay(30_000L)
                riprovaInCorso = false
                aggiornaTuttiIRiquadri(app)
            }
        }

        // se un dato manca in questo scaricamento, tengo l'ultimo valore noto
        private suspend fun carica(ctx: Context, vecchio: SnapshotRiquadri?): SnapshotRiquadri? {
            val spot = posizioneRiquadri(ctx)
            val d = loadAll(spot, ctx)
            if (d.vuoto) return null
            val adesso = System.currentTimeMillis()
            val cur = d.f?.optJSONObject("current")
            val fh = d.f?.optJSONObject("hourly")
            val mh = d.m?.optJSONObject("hourly")
            val daily = d.fd?.optJSONObject("daily")
            val ev = eventiLuna(inizioGiorno(adesso), spot.lat, spot.lng)
            val serieMarea = series(mh, "sea_level_height_msl")
            val serieOnda = series(mh, "wave_height")
            val serieVento = series(fh, "wind_speed_10m")
            val seriePress = series(fh, "pressure_msl")
            return SnapshotRiquadri(
                tempo = adesso,
                completo = !d.incompleto,
                temp = cur.num("temperature_2m") ?: vecchio?.temp,
                codice = cur.num("weather_code")?.toInt() ?: vecchio?.codice,
                ventoKn = cur.num("wind_speed_10m") ?: at(serieVento, adesso) ?: vecchio?.ventoKn,
                ventoDir = cur.num("wind_direction_10m") ?: nearest(series(fh, "wind_direction_10m"), adesso) ?: vecchio?.ventoDir,
                ondaM = at(serieOnda, adesso) ?: vecchio?.ondaM,
                ondaDir = nearest(series(mh, "wave_direction"), adesso) ?: vecchio?.ondaDir,
                alba = parseTime(daily?.optJSONArray("sunrise")?.optString(0)) ?: vecchio?.alba,
                tramonto = parseTime(daily?.optJSONArray("sunset")?.optString(0)) ?: vecchio?.tramonto,
                lunaPerc = (illuminazioneLuna(adesso) * 100).roundToInt(),
                lunaSorge = ev.sorge,
                lunaTramonta = ev.tramonta,
                marea = serieMarea ?: vecchio?.marea,
                onda = serieOnda ?: vecchio?.onda,
                vento = serieVento ?: vecchio?.vento,
                pressione = seriePress ?: vecchio?.pressione,
                lat = spot.lat,
                lon = spot.lng
            )
        }
    }
}

@SuppressLint("MissingPermission")
private suspend fun posizioneRiquadri(ctx: Context): Spot {
    val ok = ctx.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
        ctx.checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
    if (ok) {
        val s = withTimeoutOrNull(8_000) {
            suspendCancellableCoroutine<Spot?> { c ->
                try {
                    LocationServices.getFusedLocationProviderClient(ctx)
                        .lastLocation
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
        if (s != null) return s
    }
    return SPOT_FISSO
}

val SERVIZI_RIQUADRI: List<Class<*>> = listOf(
    MeteoService::class.java,
    SoleService::class.java,
    LunaService::class.java,
    LunaOrariService::class.java,
    VentoService::class.java,
    OndaService::class.java,
    CurvaTestoService::class.java,
    QuotaService::class.java
)

fun aggiornaTuttiIRiquadri(app: Context) {
    for (c in SERVIZI_RIQUADRI) {
        try {
            ComplicationDataSourceUpdateRequester
                .create(app, ComponentName(app, c))
                .requestUpdateAll()
        } catch (e: Exception) {
        }
    }
}

// Chiede al sistema di svegliare l'app appena c'e' una rete, anche se il processo e' stato chiuso.
fun pianificaRiprovaRete(ctx: Context) {
    try {
        val js = ctx.applicationContext.getSystemService(JobScheduler::class.java) ?: return
        val info = JobInfo.Builder(4711, ComponentName(ctx.applicationContext, RiprovaJob::class.java))
            .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
            .setMinimumLatency(15_000L)
            .setOverrideDeadline(10 * 60_000L)
            .build()
        js.schedule(info)
    } catch (e: Exception) {
    }
}

class RiprovaJob : JobService() {
    override fun onStartJob(params: JobParameters?): Boolean {
        aggiornaTuttiIRiquadri(applicationContext)
        return false
    }

    override fun onStopJob(params: JobParameters?): Boolean = false
}

abstract class RiquadroBase : SuspendingComplicationDataSourceService() {
    protected abstract fun anteprima(): Pair<String, String>
    protected abstract fun valori(s: SnapshotRiquadri): Pair<String, String>?

    override fun getPreviewData(type: ComplicationType): ComplicationData? {
        if (type != ComplicationType.SHORT_TEXT) return null
        val a = anteprima()
        return costruisciRiquadro(a.first, a.second)
    }

    override suspend fun onComplicationRequest(request: ComplicationRequest): ComplicationData? {
        if (request.complicationType != ComplicationType.SHORT_TEXT) return NoDataComplicationData()
        val s = SnapshotRiquadri.ottieni(this) ?: return NoDataComplicationData()
        val v = valori(s) ?: return NoDataComplicationData()
        return costruisciRiquadro(v.first, v.second)
    }
}

class VentoService : RiquadroBase() {
    override fun anteprima(): Pair<String, String> = Pair("18 kn", "NE")
    override fun valori(s: SnapshotRiquadri): Pair<String, String>? {
        val kn = s.ventoKn ?: return null
        return Pair(kn.roundToInt().toString() + " kn", punto(s.ventoDir))
    }
}

class OndaService : RiquadroBase() {
    override fun anteprima(): Pair<String, String> = Pair("1,2 m", "NO")
    override fun valori(s: SnapshotRiquadri): Pair<String, String>? {
        val h = s.ondaM ?: return null
        return Pair(String.format(Locale.getDefault(), "%.1f m", h), punto(s.ondaDir))
    }
}

class MeteoService : RiquadroBase() {
    override fun anteprima(): Pair<String, String> = Pair("16\u00B0", "SERENO")
    override fun valori(s: SnapshotRiquadri): Pair<String, String>? {
        val t = s.temp ?: return null
        return Pair(t.roundToInt().toString() + "\u00B0", cieloTesto(s.codice))
    }
}

class SoleService : RiquadroBase() {
    override fun anteprima(): Pair<String, String> = Pair("\u219106:52", "\u219316:48")
    override fun valori(s: SnapshotRiquadri): Pair<String, String>? =
        Pair("\u2191" + ora(s.alba), "\u2193" + ora(s.tramonto))
}

class LunaService : RiquadroBase() {
    // si calcola da solo, non serve la rete
    override suspend fun onComplicationRequest(request: ComplicationRequest): ComplicationData? {
        if (request.complicationType != ComplicationType.SHORT_TEXT) return NoDataComplicationData()
        val perc = (illuminazioneLuna(System.currentTimeMillis()) * 100).roundToInt()
        return costruisciRiquadro(perc.toString() + "%", "LUNA")
    }

    override fun anteprima(): Pair<String, String> = Pair("62%", "LUNA")
    override fun valori(s: SnapshotRiquadri): Pair<String, String>? =
        Pair(s.lunaPerc.toString() + "%", "LUNA")
}

class LunaOrariService : RiquadroBase() {
    // si calcola da solo, non serve la rete
    override suspend fun onComplicationRequest(request: ComplicationRequest): ComplicationData? {
        if (request.complicationType != ComplicationType.SHORT_TEXT) return NoDataComplicationData()
        val sp = SnapshotRiquadri.posizioneNota()
        val ev = eventiLuna(inizioGiorno(System.currentTimeMillis()), sp.lat, sp.lng)
        return costruisciRiquadro("\u2191" + ora(ev.sorge), "\u2193" + ora(ev.tramonta))
    }

    override fun anteprima(): Pair<String, String> = Pair("\u219119:42", "\u219309:15")
    override fun valori(s: SnapshotRiquadri): Pair<String, String>? =
        Pair("\u2191" + ora(s.lunaSorge), "\u2193" + ora(s.lunaTramonta))
}


// Quota dal barometro: si usa la pressione al livello del mare del meteo come riferimento.
class QuotaService : SuspendingComplicationDataSourceService() {
    override fun getPreviewData(type: ComplicationType): ComplicationData? {
        if (type != ComplicationType.SHORT_TEXT) return null
        return costruisciRiquadro("12 m", "QUOTA")
    }

    override suspend fun onComplicationRequest(request: ComplicationRequest): ComplicationData? {
        if (request.complicationType != ComplicationType.SHORT_TEXT) return NoDataComplicationData()
        val p = leggiPressione(this) ?: return NoDataComplicationData()
        val s = SnapshotRiquadri.ottieni(this)
        val p0 = s?.let { at(it.pressione, System.currentTimeMillis()) } ?: 1013.25
        val q = SensorManager.getAltitude(p0.toFloat(), p).roundToInt()
        return costruisciRiquadro(q.toString() + " m", "QUOTA")
    }

    private suspend fun leggiPressione(ctx: Context): Float? = withTimeoutOrNull(4_000L) {
        suspendCancellableCoroutine<Float?> { c ->
            val sm = ctx.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
            val sensore = sm?.getDefaultSensor(Sensor.TYPE_PRESSURE)
            if (sm == null || sensore == null) {
                c.resume(null)
            } else {
                val l = object : SensorEventListener {
                    override fun onSensorChanged(e: SensorEvent) {
                        sm.unregisterListener(this)
                        if (c.isActive) c.resume(e.values[0])
                    }

                    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
                }
                sm.registerListener(l, sensore, SensorManager.SENSOR_DELAY_NORMAL)
                c.invokeOnCancellation { sm.unregisterListener(l) }
            }
        }
    }
}
