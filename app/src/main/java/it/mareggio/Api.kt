package it.mareggio

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

data class Spot(val nome: String, val lat: Double, val lng: Double)

// Posizione di ripiego se il GPS non risponde
val SPOT_FISSO = Spot("Bari", 41.1171, 16.8719)

class Data(
    val f: JSONObject?,   // meteo corrente + orario
    val m: JSONObject?,   // marino orario
    val fd: JSONObject?,  // meteo giornaliero
    val md: JSONObject?,  // marino giornaliero
    val now: Long,
    val daCache: Boolean = false   // almeno un dato viene dalla copia salvata (rete non pronta)
) {
    val vuoto: Boolean get() = f == null && m == null
    val incompleto: Boolean get() = daCache || f == null || m == null || fd == null || md == null
}

// Copia su disco dell'ultimo scaricamento riuscito: all'avvio dell'orologio la rete puo' metterci
// minuti, intanto si mostrano i valori salvati (validi per qualche ora).
private const val PREF_CACHE = "cache_dati"
private const val CACHE_MAX_MS = 12 * 3_600_000L

private fun salvaCache(ctx: Context, chiave: String, j: JSONObject) {
    try {
        ctx.applicationContext.getSharedPreferences(PREF_CACHE, Context.MODE_PRIVATE).edit()
            .putString(chiave, j.toString())
            .putLong(chiave + "_t", System.currentTimeMillis())
            .apply()
    } catch (e: Exception) {
    }
}

private fun leggiCache(ctx: Context, chiave: String): JSONObject? {
    return try {
        val p = ctx.applicationContext.getSharedPreferences(PREF_CACHE, Context.MODE_PRIVATE)
        val t = p.getLong(chiave + "_t", 0L)
        val txt = p.getString(chiave, null)
        if (txt == null || System.currentTimeMillis() - t > CACHE_MAX_MS) null else JSONObject(txt)
    } catch (e: Exception) {
        null
    }
}

private fun getJson(url: String): JSONObject? {
    return try {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 10_000
        c.readTimeout = 15_000
        val s = c.inputStream.bufferedReader().use { it.readText() }
        JSONObject(s)
    } catch (e: Exception) {
        null
    }
}

suspend fun loadAll(s: Spot, ctx: Context? = null): Data = withContext(Dispatchers.IO) {
    val pos = "latitude=${s.lat}&longitude=${s.lng}&timezone=auto&wind_speed_unit=kn"
    val fw = "https://api.open-meteo.com/v1/forecast?$pos"
    val mw = "https://marine-api.open-meteo.com/v1/marine?latitude=${s.lat}&longitude=${s.lng}&timezone=auto"
    coroutineScope {
        val f = async {
            getJson(
                "$fw&current=temperature_2m,relative_humidity_2m,pressure_msl,wind_speed_10m,wind_direction_10m,wind_gusts_10m,weather_code,is_day" +
                    "&hourly=pressure_msl,wind_speed_10m,wind_direction_10m,relative_humidity_2m&past_days=1&forecast_days=3"
            )
        }
        val m = async {
            getJson("$mw&hourly=wave_height,wave_direction,sea_level_height_msl&past_days=1&forecast_days=3")
        }
        val fd = async {
            getJson(
                "$fw&daily=weather_code,temperature_2m_max,temperature_2m_min,precipitation_probability_max," +
                    "precipitation_sum,wind_speed_10m_max,wind_gusts_10m_max,sunrise,sunset&hourly=relative_humidity_2m&forecast_days=7"
            )
        }
        val md = async { getJson("$mw&daily=wave_height_max&forecast_days=7") }
        var daCache = false
        fun scegli(chiave: String, nuovo: JSONObject?): JSONObject? {
            if (ctx == null) return nuovo
            if (nuovo != null) {
                salvaCache(ctx, chiave, nuovo)
                return nuovo
            }
            val vecchio = leggiCache(ctx, chiave)
            if (vecchio != null) daCache = true
            return vecchio
        }
        val rf = scegli("f", f.await())
        val rm = scegli("m", m.await())
        val rfd = scegli("fd", fd.await())
        val rmd = scegli("md", md.await())
        Data(rf, rm, rfd, rmd, System.currentTimeMillis(), daCache)
    }
}
