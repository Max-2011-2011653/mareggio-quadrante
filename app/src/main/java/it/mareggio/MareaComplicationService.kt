package it.mareggio

import android.Manifest
import android.annotation.SuppressLint
import android.content.pm.PackageManager
import androidx.wear.watchface.complications.data.ComplicationData
import androidx.wear.watchface.complications.data.ComplicationType
import androidx.wear.watchface.complications.data.NoDataComplicationData
import androidx.wear.watchface.complications.data.PlainComplicationText
import androidx.wear.watchface.complications.data.ShortTextComplicationData
import androidx.wear.watchface.complications.datasource.ComplicationRequest
import androidx.wear.watchface.complications.datasource.SuspendingComplicationDataSourceService
import com.google.android.gms.location.LocationServices
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume

// Passa al quadrante l'orario della prossima alta o bassa marea.
class MareaComplicationService : SuspendingComplicationDataSourceService() {

    override fun getPreviewData(type: ComplicationType): ComplicationData? {
        if (type != ComplicationType.SHORT_TEXT) return null
        return costruisci("14:30", "ALTA")
    }

    override suspend fun onComplicationRequest(request: ComplicationRequest): ComplicationData? {
        if (request.complicationType != ComplicationType.SHORT_TEXT) return NoDataComplicationData()
        val spot = posizione()
        val d = loadAll(spot, this)
        if (d.vuoto) return NoDataComplicationData()
        val mh = d.m?.optJSONObject("hourly")
        val marea = series(mh, "sea_level_height_msl") ?: return NoDataComplicationData()
        val ora = System.currentTimeMillis()
        val prossimo = tideExtremes(marea, ora, 8).firstOrNull { it.t > ora }
            ?: return NoDataComplicationData()
        return costruisci(hhmm(prossimo.t), if (prossimo.alta) "ALTA" else "BASSA")
    }

    private fun costruisci(testo: String, titolo: String): ComplicationData =
        ShortTextComplicationData.Builder(
            PlainComplicationText.Builder(testo).build(),
            PlainComplicationText.Builder("Prossima marea").build()
        ).setTitle(PlainComplicationText.Builder(titolo).build()).build()

    @SuppressLint("MissingPermission")
    private suspend fun posizione(): Spot {
        val ok = checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
            checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
        if (ok) {
            val s = withTimeoutOrNull(8_000) {
                suspendCancellableCoroutine<Spot?> { c ->
                    try {
                        LocationServices.getFusedLocationProviderClient(this@MareaComplicationService)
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
}
