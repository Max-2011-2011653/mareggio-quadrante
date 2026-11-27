package it.mareggio

import java.time.Instant
import java.time.ZoneId
import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

// Calcoli astronomici a bassa precisione (errore di pochi minuti), senza rete.

private const val RAD = Math.PI / 180.0

private fun giulianoDi(ms: Long): Double = ms / 86_400_000.0 + 2440587.5

private fun norm360(x: Double): Double {
    val r = x % 360.0
    return if (r < 0) r + 360.0 else r
}

private fun norm180(x: Double): Double {
    val r = norm360(x)
    return if (r > 180.0) r - 360.0 else r
}

private fun gmst(jd: Double): Double = norm360(280.46061837 + 360.98564736629 * (jd - 2451545.0))

/** Inizio (mezzanotte locale) del giorno che contiene ms. */
fun inizioGiorno(ms: Long): Long {
    val z = ZoneId.systemDefault()
    return Instant.ofEpochMilli(ms).atZone(z).toLocalDate().atStartOfDay(z).toInstant().toEpochMilli()
}

/** Altezza del sole sull'orizzonte, in gradi. */
fun altezzaSole(ms: Long, lat: Double, lon: Double): Double {
    val jd = giulianoDi(ms)
    val n = jd - 2451545.0
    val l = norm360(280.460 + 0.9856474 * n)
    val g = norm360(357.528 + 0.9856003 * n) * RAD
    val lambda = (l + 1.915 * sin(g) + 0.020 * sin(2 * g)) * RAD
    val eps = (23.439 - 0.0000004 * n) * RAD
    val ra = atan2(cos(eps) * sin(lambda), cos(lambda)) / RAD
    val dec = asin(sin(eps) * sin(lambda))
    val ha = (gmst(jd) + lon - ra) * RAD
    val latR = lat * RAD
    return asin(sin(latR) * sin(dec) + cos(latR) * cos(dec) * cos(ha)) / RAD
}

class PosLuna(val altezza: Double, val angoloOrario: Double)

/** Altezza e angolo orario (gradi, -180..180) della luna. */
fun posizioneLuna(tempoMs: Long, lat: Double, lon: Double): PosLuna {
    val jd = giulianoDi(tempoMs)
    val d = jd - 2451543.5
    val nDeg = norm360(125.1228 - 0.0529538083 * d)
    val wDeg = norm360(318.0634 + 0.1643573223 * d)
    val mDeg = norm360(115.3654 + 13.0649929509 * d)
    val n = nDeg * RAD
    val w = wDeg * RAD
    val m = mDeg * RAD
    val inc = 5.1454 * RAD
    val a = 60.2666
    val e = 0.054900

    var ecc = m + e * sin(m) * (1.0 + e * cos(m))
    ecc -= (ecc - e * sin(ecc) - m) / (1.0 - e * cos(ecc))
    val xv = a * (cos(ecc) - e)
    val yv = a * sqrt(1.0 - e * e) * sin(ecc)
    val v = atan2(yv, xv)
    var r = sqrt(xv * xv + yv * yv)
    val vw = v + w
    val xh = r * (cos(n) * cos(vw) - sin(n) * sin(vw) * cos(inc))
    val yh = r * (sin(n) * cos(vw) + cos(n) * sin(vw) * cos(inc))
    val zh = r * sin(vw) * sin(inc)
    var lonEcl = atan2(yh, xh) / RAD
    var latEcl = atan2(zh, sqrt(xh * xh + yh * yh)) / RAD

    // perturbazioni principali
    val anomSoleDeg = norm360(356.0470 + 0.9856002585 * d)
    val wSoleDeg = norm360(282.9404 + 4.70935E-5 * d)
    val ms = anomSoleDeg * RAD
    val ls = norm360(anomSoleDeg + wSoleDeg) * RAD
    val lm = norm360(mDeg + wDeg + nDeg) * RAD
    val dd = lm - ls
    val f = lm - n

    lonEcl += -1.274 * sin(m - 2 * dd) + 0.658 * sin(2 * dd) - 0.186 * sin(ms) -
        0.059 * sin(2 * m - 2 * dd) - 0.057 * sin(m - 2 * dd + ms) + 0.053 * sin(m + 2 * dd) +
        0.046 * sin(2 * dd - ms) + 0.041 * sin(m - ms) - 0.035 * sin(dd) - 0.031 * sin(m + ms) -
        0.015 * sin(2 * f - 2 * dd) + 0.011 * sin(m - 4 * dd)
    latEcl += -0.173 * sin(f - 2 * dd) - 0.055 * sin(m - f - 2 * dd) - 0.046 * sin(m + f - 2 * dd) +
        0.033 * sin(f + 2 * dd) + 0.017 * sin(2 * m + f)
    r += -0.58 * cos(m - 2 * dd) - 0.46 * cos(2 * dd)

    val lonR = lonEcl * RAD
    val latR = latEcl * RAD
    val x = r * cos(lonR) * cos(latR)
    val y = r * sin(lonR) * cos(latR)
    val z = r * sin(latR)
    val ecl = (23.4393 - 3.563E-7 * d) * RAD
    val xe = x
    val ye = y * cos(ecl) - z * sin(ecl)
    val ze = y * sin(ecl) + z * cos(ecl)
    val ra = atan2(ye, xe) / RAD
    val dec = atan2(ze, sqrt(xe * xe + ye * ye))

    val ha = norm180(gmst(jd) + lon - ra)
    val lat0 = lat * RAD
    val alt = asin(sin(lat0) * sin(dec) + cos(lat0) * cos(dec) * cos(ha * RAD)) / RAD
    return PosLuna(alt, ha)
}

class EventiLuna(val sorge: Long?, val tramonta: Long?)

/** Sorgere e tramonto della luna nella giornata locale che inizia a inizioMs. */
fun eventiLuna(inizioMs: Long, lat: Double, lon: Double): EventiLuna {
    val passo = 10 * 60_000L
    val soglia = 0.125
    var sorge: Long? = null
    var tramonta: Long? = null
    var tPrec = inizioMs
    var hPrec = posizioneLuna(tPrec, lat, lon).altezza - soglia
    val fine = inizioMs + 24 * 3_600_000L
    var t = inizioMs + passo
    while (t <= fine) {
        val h = posizioneLuna(t, lat, lon).altezza - soglia
        if (hPrec < 0 && h >= 0 && sorge == null) {
            sorge = tPrec + (passo * (-hPrec / (h - hPrec))).toLong()
        } else if (hPrec >= 0 && h < 0 && tramonta == null) {
            tramonta = tPrec + (passo * (hPrec / (hPrec - h))).toLong()
        }
        tPrec = t
        hPrec = h
        t += passo
    }
    return EventiLuna(sorge, tramonta)
}
