package it.mareggio

import androidx.compose.ui.graphics.Color
import org.json.JSONObject
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import kotlin.math.abs
import kotlin.math.roundToInt

const val H1 = 3_600_000L

val C_TEAL = Color(0xFF4FD1B5)
val C_YELLOW = Color(0xFFF2E04B)
val C_ORANGE = Color(0xFFF2A03B)
val C_RED = Color(0xFFE8573F)
val C_PURPLE = Color(0xFFB23CD6)
val C_BLUE = Color(0xFF5AA9D6)
val C_WHITE = Color(0xFFE6F0EE)
val C_GRAY = Color(0xFF8FA9B0)

private val DIRS = arrayOf(
    "N", "NNE", "NE", "ENE", "E", "ESE", "SE", "SSE",
    "S", "SSO", "SO", "OSO", "O", "ONO", "NO", "NNO"
)
private val GIORNI = arrayOf("Lun", "Mar", "Mer", "Gio", "Ven", "Sab", "Dom")

fun dirName(d: Double): String {
    val i = (Math.round(d / 22.5).toInt() % 16 + 16) % 16
    return DIRS[i]
}

private fun pad2(n: Int) = if (n < 10) "0$n" else "$n"

fun hhmm(ms: Long): String {
    val d = LocalDateTime.ofInstant(Instant.ofEpochMilli(ms), ZoneId.systemDefault())
    return pad2(d.hour) + ":" + pad2(d.minute)
}

fun hourOf(ms: Long): Int =
    LocalDateTime.ofInstant(Instant.ofEpochMilli(ms), ZoneId.systemDefault()).hour

fun parseTime(s: String?): Long? {
    if (s == null) return null
    return try {
        LocalDateTime.parse(s).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
    } catch (e: Exception) {
        null
    }
}

// ---------- serie orarie ----------
class Series(val t: LongArray, val v: Array<Double?>)

fun series(h: JSONObject?, key: String): Series? {
    if (h == null) return null
    val ta = h.optJSONArray("time") ?: return null
    val va = h.optJSONArray(key) ?: return null
    val n = minOf(ta.length(), va.length())
    val t = LongArray(n) { parseTime(ta.optString(it)) ?: Long.MIN_VALUE }
    val v = Array<Double?>(n) { if (va.isNull(it)) null else va.optDouble(it) }
    return Series(t, v)
}

fun at(s: Series?, t: Long): Double? {
    if (s == null) return null
    val n = s.t.size
    if (n < 2 || t < s.t[0] || t > s.t[n - 1]) return null
    var i = 0
    while (i < n - 2 && s.t[i + 1] <= t) i++
    val a = s.v[i] ?: return null
    val b = s.v[i + 1] ?: return null
    return a + (b - a) * (t - s.t[i]).toDouble() / (s.t[i + 1] - s.t[i]).toDouble()
}

fun nearest(s: Series?, t: Long): Double? {
    if (s == null) return null
    var best = -1
    var bd = Long.MAX_VALUE
    for (i in s.t.indices) {
        val d = abs(s.t[i] - t)
        if (d < bd) {
            bd = d
            best = i
        }
    }
    if (best < 0 || bd > 2 * H1) return null
    return s.v[best]
}

// ---------- colori a soglie ----------
fun windColor(k: Double) = when {
    k < 8 -> C_TEAL
    k < 14 -> C_YELLOW
    k < 20 -> C_ORANGE
    k < 27 -> C_RED
    else -> C_PURPLE
}

fun waveColor(m: Double) = when {
    m < 0.5 -> C_TEAL
    m < 1.0 -> C_YELLOW
    m < 1.5 -> C_ORANGE
    m < 2.5 -> C_RED
    else -> C_PURPLE
}

fun tempColor(c: Double) = when {
    c < 8 -> C_BLUE
    c < 16 -> C_TEAL
    c < 24 -> C_YELLOW
    c < 30 -> C_ORANGE
    else -> C_RED
}

fun humColor(h: Double) = when {
    h < 30 -> C_ORANGE
    h <= 70 -> C_TEAL
    else -> C_BLUE
}

// ---------- pressione ----------
class PTrend(val p: Double, val word: String, val color: Color, val heading: Float?)

fun pressureTrend(s: Series?, now: Long, current: Double?): PTrend? {
    val p = current ?: at(s, now) ?: return null
    val p0 = at(s, now - 3 * H1)
    var word = "dati incompleti"
    var color = C_WHITE
    var heading: Float? = null
    if (p0 != null) {
        val d = p - p0
        heading = 90f
        word = "stabile"
        when {
            d <= -3 -> { word = "in forte calo"; color = C_RED; heading = 180f }
            d <= -1 -> { word = "in calo"; color = C_ORANGE; heading = 135f }
            d >= 3 -> { word = "in forte salita"; color = C_YELLOW; heading = 0f }
            d >= 1 -> { word = "in salita"; color = C_TEAL; heading = 45f }
        }
    }
    return PTrend(p, word, color, heading)
}

// ---------- marea ----------
class Estremo(val alta: Boolean, val t: Long, val v: Double)

fun tideExtremes(s: Series?, now: Long, count: Int): List<Estremo> {
    val out = ArrayList<Estremo>()
    if (s == null) return out
    for (i in 1 until s.t.size - 1) {
        if (s.t[i] <= now) continue
        val a = s.v[i - 1] ?: continue
        val b = s.v[i] ?: continue
        val c = s.v[i + 1] ?: continue
        if (b >= a && b >= c && (b > a || b > c)) out.add(Estremo(true, s.t[i], b))
        else if (b <= a && b <= c && (b < a || b < c)) out.add(Estremo(false, s.t[i], b))
        if (out.size >= count) break
    }
    return out
}

class TideCurve(val pts: List<Pair<Long, Double?>>, val min: Double, val max: Double, val nowIdx: Int)

fun tideCurve(s: Series?, now: Long): TideCurve? {
    if (s == null) return null
    val stepMs = 45 * 60_000L
    val start = now - 6 * H1
    val end = now + 18 * H1
    val pts = ArrayList<Pair<Long, Double?>>()
    var t = start
    while (t <= end) {
        pts.add(Pair(t, at(s, t)))
        t += stepMs
    }
    val vals = pts.mapNotNull { it.second }
    if (vals.isEmpty()) return null
    var nowIdx = 0
    for (i in pts.indices) if (pts[i].first <= now) nowIdx = i
    return TideCurve(pts, vals.min(), vals.max(), nowIdx)
}

// ---------- riepilogo pagina "Dati" ----------
class Riga(val label: String, val value: String, val color: Color, val arrow: Float?)

class Summary(val rows: List<Riga>, val ts: String, val temp: Double?, val hum: Double?)

private fun JSONObject?.num(key: String): Double? =
    if (this == null || isNull(key)) null else optDouble(key)

fun summary(f: JSONObject?, m: JSONObject?, now: Long): Summary {
    val cur = f?.optJSONObject("current")
    val fh = f?.optJSONObject("hourly")
    val mh = m?.optJSONObject("hourly")
    val rows = ArrayList<Riga>()

    // vento
    val kn = cur.num("wind_speed_10m") ?: at(series(fh, "wind_speed_10m"), now)
    val dir = cur.num("wind_direction_10m") ?: nearest(series(fh, "wind_direction_10m"), now)
    val gust = cur.num("wind_gusts_10m")
    if (kn != null) {
        rows.add(
            Riga(
                "VENTO" + (if (gust != null) " · raff. ${gust.roundToInt()}" else ""),
                "${kn.roundToInt()} kn" + (if (dir != null) " ${dirName(dir)}" else ""),
                windColor(kn),
                if (dir != null) ((dir + 180) % 360).toFloat() else null
            )
        )
    } else rows.add(Riga("VENTO", "--", C_GRAY, null))

    // onda
    val wave = at(series(mh, "wave_height"), now)
    val wdir = nearest(series(mh, "wave_direction"), now)
    if (wave != null) {
        rows.add(
            Riga(
                "ONDA" + (if (wdir != null) " · da ${dirName(wdir)}" else ""),
                "%.1f m".format(wave),
                waveColor(wave),
                if (wdir != null) ((wdir + 180) % 360).toFloat() else null
            )
        )
    } else rows.add(Riga("ONDA", "--", C_GRAY, null))

    // pressione
    val pt = pressureTrend(series(fh, "pressure_msl"), now, cur.num("pressure_msl"))
    if (pt != null) rows.add(Riga("PRESSIONE · " + pt.word, "${pt.p.roundToInt()} hPa", pt.color, pt.heading))
    else rows.add(Riga("PRESSIONE", "--", C_GRAY, null))

    // marea
    val ts = series(mh, "sea_level_height_msl")
    val lvl = at(ts, now)
    if (lvl != null) {
        val ahead = at(ts, now + H1)
        val rising = if (ahead != null) ahead > lvl else null
        val next = tideExtremes(ts, now, 1).firstOrNull()
        val label = "MAREA" +
            (if (rising == true) " · sale" else if (rising == false) " · scende" else "") +
            (if (next != null) (if (next.alta) " · alta " else " · bassa ") + hhmm(next.t) else "")
        rows.add(Riga(label, (if (lvl >= 0) "+" else "") + "%.2f m".format(lvl), C_BLUE, null))
    } else rows.add(Riga("MAREA", "--", C_GRAY, null))

    return Summary(rows, hhmm(now), cur.num("temperature_2m"), cur.num("relative_humidity_2m"))
}

// ---------- tabelle a 7 giorni ----------
class Cella(val text: String, val color: Color)

class RigaGiorno(val giorno: String, val c1: Cella, val c2: Cella, val c3: Cella, val c4: Cella)

private fun pick(o: JSONObject?, key: String, i: Int): Double? {
    val a = o?.optJSONArray(key) ?: return null
    return if (i < a.length() && !a.isNull(i)) a.optDouble(i) else null
}

private fun nomeGiorno(times: org.json.JSONArray, i: Int): String {
    if (i == 0) return "Oggi"
    return try {
        GIORNI[LocalDate.parse(times.getString(i).take(10)).dayOfWeek.value - 1]
    } catch (e: Exception) {
        "--"
    }
}

private val ND = Cella("-", C_GRAY)

// Meteo-marino: giorno, vento max (nodi), onda max (m), pioggia (mm)
fun weekMarine(fd: JSONObject?, md: JSONObject?): List<RigaGiorno> {
    val d = fd?.optJSONObject("daily")
    val m = md?.optJSONObject("daily")
    val times = d?.optJSONArray("time") ?: m?.optJSONArray("time") ?: return emptyList()
    val out = ArrayList<RigaGiorno>()
    for (i in 0 until minOf(7, times.length())) {
        val w = pick(d, "wind_speed_10m_max", i)
        val g = pick(d, "wind_gusts_10m_max", i)
        val wv = pick(m, "wave_height_max", i)
        val r = pick(d, "precipitation_sum", i)
        out.add(
            RigaGiorno(
                nomeGiorno(times, i),
                if (w != null) Cella("${w.roundToInt()}", windColor(w)) else ND,
                if (g != null) Cella("${g.roundToInt()}", windColor(g)) else ND,
                if (wv != null) Cella("%.1f".format(wv), waveColor(wv)) else ND,
                if (r != null) Cella(if (r < 0.1) "0" else "%.0f".format(r), if (r >= 5) C_BLUE else C_GRAY) else ND
            )
        )
    }
    return out
}

class Cielo(val icona: String, val testo: String)

fun cielo(code: Int?): Cielo = when (code) {
    null -> Cielo("·", "--")
    0 -> Cielo("☀", "sereno")
    1, 2 -> Cielo("🌤", "poco nuvoloso")
    3 -> Cielo("☁", "coperto")
    45, 48 -> Cielo("🌫", "nebbia")
    in 51..57 -> Cielo("🌦", "pioviggine")
    in 61..67 -> Cielo("🌧", "pioggia")
    in 71..77 -> Cielo("❄", "neve")
    in 80..82 -> Cielo("🌦", "rovesci")
    in 95..99 -> Cielo("⛈", "temporale")
    else -> Cielo("·", "--")
}

// Previsioni: giorno, icona cielo, min/max, umidità media, pioggia %
fun weekForecast(fd: JSONObject?): List<RigaGiorno> {
    val d = fd?.optJSONObject("daily") ?: return emptyList()
    val times = d.optJSONArray("time") ?: return emptyList()
    val hum = series(fd.optJSONObject("hourly"), "relative_humidity_2m")
    val out = ArrayList<RigaGiorno>()
    for (i in 0 until minOf(7, times.length())) {
        val code = pick(d, "weather_code", i)?.toInt()
        val tmin = pick(d, "temperature_2m_min", i)
        val tmax = pick(d, "temperature_2m_max", i)
        val rain = pick(d, "precipitation_probability_max", i)
        val prefix = times.optString(i).take(10)
        var sum = 0.0
        var n = 0
        if (hum != null) {
            for (k in hum.t.indices) {
                val v = hum.v[k] ?: continue
                val day = try {
                    LocalDateTime.ofInstant(Instant.ofEpochMilli(hum.t[k]), ZoneId.systemDefault()).toLocalDate().toString()
                } catch (e: Exception) { "" }
                if (day == prefix) { sum += v; n++ }
            }
        }
        val h = if (n > 0) sum / n else null
        out.add(
            RigaGiorno(
                nomeGiorno(times, i),
                Cella(cielo(code).icona, C_WHITE),
                if (tmin != null && tmax != null) Cella("${tmin.roundToInt()}/${tmax.roundToInt()}", tempColor(tmax)) else ND,
                if (h != null) Cella("${h.roundToInt()}%", humColor(h)) else ND,
                if (rain != null) Cella("${rain.roundToInt()}%", if (rain >= 50) C_BLUE else C_GRAY) else ND
            )
        )
    }
    return out
}
