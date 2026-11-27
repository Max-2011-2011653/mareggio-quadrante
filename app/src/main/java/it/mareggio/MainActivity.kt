package it.mareggio

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.wear.compose.foundation.lazy.ScalingLazyColumn
import androidx.wear.compose.foundation.lazy.items
import androidx.wear.compose.material.MaterialTheme
import androidx.wear.compose.material.Text
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority
import com.google.android.gms.tasks.CancellationTokenSource
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume
import kotlin.math.roundToInt

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent { MareggioApp() }
    }
}

private val PERMESSI = arrayOf(
    Manifest.permission.ACCESS_FINE_LOCATION,
    Manifest.permission.ACCESS_COARSE_LOCATION,
    Manifest.permission.BODY_SENSORS,
    Manifest.permission.ACTIVITY_RECOGNITION
)

private fun manca(ctx: Context, p: String): Boolean =
    ctx.checkSelfPermission(p) != PackageManager.PERMISSION_GRANTED

private fun mancaSempre(ctx: Context): Boolean =
    Build.VERSION.SDK_INT >= 29 && manca(ctx, Manifest.permission.ACCESS_BACKGROUND_LOCATION)

private fun haPermesso(ctx: Context): Boolean =
    ctx.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
        ctx.checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED

@SuppressLint("MissingPermission")
private suspend fun posizione(ctx: Context): Location? = withTimeoutOrNull(25_000) {
    suspendCancellableCoroutine<Location?> { c ->
        val cts = CancellationTokenSource()
        c.invokeOnCancellation { cts.cancel() }
        LocationServices.getFusedLocationProviderClient(ctx)
            .getCurrentLocation(Priority.PRIORITY_BALANCED_POWER_ACCURACY, cts.token)
            .addOnSuccessListener { if (c.isActive) c.resume(it) }
            .addOnFailureListener { if (c.isActive) c.resume(null) }
    }
}

@Composable
fun MareggioApp() {
    val ctx = LocalContext.current
    var perm by remember { mutableStateOf(haPermesso(ctx)) }
    var gps by remember { mutableStateOf("cerco") } // cerco | ok | no
    var spot by remember { mutableStateOf(SPOT_FISSO) }
    var data by remember { mutableStateOf<Data?>(null) }

    val launcherSempre = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        perm = haPermesso(ctx)
        if (!perm) gps = "no"
        else if (mancaSempre(ctx)) launcherSempre.launch(Manifest.permission.ACCESS_BACKGROUND_LOCATION)
    }
    LaunchedEffect(Unit) {
        if (PERMESSI.any { manca(ctx, it) }) launcher.launch(PERMESSI)
        else if (mancaSempre(ctx)) launcherSempre.launch(Manifest.permission.ACCESS_BACKGROUND_LOCATION)
    }
    LaunchedEffect(perm) {
        if (perm) {
            val loc = posizione(ctx)
            if (loc != null) {
                spot = Spot("GPS", Math.round(loc.latitude * 1000) / 1000.0, Math.round(loc.longitude * 1000) / 1000.0)
                gps = "ok"
            } else gps = "no"
        }
    }
    // aggiornamento ogni 10 minuti; riparte se cambia la posizione
    LaunchedEffect(spot) {
        while (true) {
            data = loadAll(spot)
            delay(10 * 60_000L)
        }
    }

    val d = data
    val sm = remember(d) { if (d != null && !d.vuoto) summary(d.f, d.m, d.now) else null }
    val curve = remember(d) { if (d != null) tideCurve(series(d.m?.optJSONObject("hourly"), "sea_level_height_msl"), d.now) else null }
    val ext = remember(d) { if (d != null) tideExtremes(series(d.m?.optJSONObject("hourly"), "sea_level_height_msl"), d.now, 4) else emptyList() }
    val marine = remember(d) { if (d != null) weekMarine(d.fd, d.md) else emptyList() }
    val prev = remember(d) { if (d != null) weekForecast(d.fd) else emptyList() }

    val info = when {
        d == null -> if (gps == "cerco") "cerco GPS..." else "carico..."
        d.vuoto -> "nessun dato (rete?)"
        else -> (if (spot.nome == "GPS") "GPS" else spot.nome + (if (gps == "no") " fisso" else "")) +
            " · " + (sm?.ts ?: "") + (if (d.incompleto) "*" else "")
    }

    val pager = rememberPagerState(pageCount = { 4 })
    MaterialTheme {
        Box(Modifier.fillMaxSize().background(Color.Black)) {
            HorizontalPager(state = pager, modifier = Modifier.fillMaxSize()) { page ->
                val dots = (0..3).joinToString(" ") { if (it == page) "●" else "○" }
                val foot = "$info  $dots"
                when (page) {
                    0 -> PaginaDati(sm, foot)
                    1 -> PaginaMarea(curve, ext, foot)
                    2 -> PaginaMeteo(sm, marine, foot)
                    else -> PaginaPrevisioni(prev, foot)
                }
            }
        }
    }
}

@Composable
private fun Foot(text: String) {
    Text(text, fontSize = 9.sp, color = C_GRAY, maxLines = 1, overflow = TextOverflow.Ellipsis, textAlign = TextAlign.Center)
}

@Composable
fun PaginaDati(sm: Summary?, foot: String) {
    Column(
        Modifier.fillMaxSize().padding(horizontal = 22.dp, vertical = 20.dp),
        verticalArrangement = Arrangement.SpaceEvenly,
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        val rows = sm?.rows ?: listOf(Riga("MAREGGIO", "...", C_WHITE, null))
        rows.forEach { r ->
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Text(r.label, fontSize = 10.sp, color = C_GRAY, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(r.value, fontSize = 20.sp, fontWeight = FontWeight.Bold, color = r.color, maxLines = 1)
                    if (r.arrow != null) {
                        Text("↑", fontSize = 20.sp, fontWeight = FontWeight.Bold, color = r.color,
                            modifier = Modifier.padding(start = 6.dp).rotate(r.arrow))
                    }
                }
            }
        }
        Foot(foot)
    }
}

@Composable
fun PaginaMarea(curve: TideCurve?, ext: List<Estremo>, foot: String) {
    Column(
        Modifier.fillMaxSize().padding(horizontal = 24.dp, vertical = 22.dp),
        verticalArrangement = Arrangement.SpaceEvenly,
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text("MAREA · 24 ore", fontSize = 11.sp, color = C_GRAY)
        if (curve == null) {
            Text("Marea non disponibile", fontSize = 14.sp, color = C_WHITE, textAlign = TextAlign.Center)
        } else {
            Canvas(Modifier.fillMaxWidth().height(80.dp)) {
                val n = (curve.pts.size - 1).coerceAtLeast(1)
                val span = maxOf(curve.max - curve.min, 0.02)
                fun px(i: Int): Float = size.width * i / n
                fun py(v: Double): Float = size.height - ((v - curve.min) / span * size.height).toFloat()
                if (curve.min < 0 && curve.max > 0) {
                    drawLine(Color(0xFF2A4552), Offset(0f, py(0.0)), Offset(size.width, py(0.0)), 1.dp.toPx())
                }
                for (i in 1..n) {
                    val a = curve.pts[i - 1].second
                    val b = curve.pts[i].second
                    if (a != null && b != null) {
                        drawLine(
                            if (i <= curve.nowIdx) Color(0xFF3A6A85) else C_BLUE,
                            Offset(px(i - 1), py(a)), Offset(px(i), py(b)),
                            3.dp.toPx(), StrokeCap.Round
                        )
                    }
                }
                drawLine(Color(0xFFF2B84B), Offset(px(curve.nowIdx), 0f), Offset(px(curve.nowIdx), size.height), 1.5.dp.toPx())
                val nv = curve.pts[curve.nowIdx].second
                if (nv != null) drawCircle(C_RED, 5.dp.toPx(), Offset(px(curve.nowIdx), py(nv)))
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                val n = curve.pts.size - 1
                for (k in 0..4) {
                    val idx = k * n / 4
                    Text(if (idx == curve.nowIdx) "ora" else "%02dh".format(hourOf(curve.pts[idx].first)), fontSize = 9.sp, color = C_GRAY)
                }
            }
            ext.take(3).forEach { e ->
                Text(
                    (if (e.alta) "ALTA " else "BASSA ") + hhmm(e.t) + " · " + (if (e.v >= 0) "+" else "") + "%.2f m".format(e.v),
                    fontSize = 12.sp, color = C_BLUE, fontWeight = FontWeight.Bold
                )
            }
        }
        Foot(foot)
    }
}

@Composable
private fun RigaTabella(r: RigaGiorno, size: Int = 12) {
    Row(Modifier.fillMaxWidth(0.82f), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
        Text(r.giorno, fontSize = size.sp, color = C_WHITE, modifier = Modifier.weight(1.1f), maxLines = 1)
        listOf(r.c1, r.c2, r.c3, r.c4).forEach { c ->
            Text(c.text, fontSize = size.sp, color = c.color, fontWeight = FontWeight.Bold, textAlign = TextAlign.Center, modifier = Modifier.weight(1f), maxLines = 1)
        }
    }
}

@Composable
private fun Intestazione(vararg t: String) {
    Row(Modifier.fillMaxWidth(0.82f), horizontalArrangement = Arrangement.SpaceBetween) {
        t.forEachIndexed { i, s ->
            Text(s, fontSize = 9.sp, color = C_GRAY, textAlign = if (i == 0) TextAlign.Start else TextAlign.Center,
                modifier = Modifier.weight(if (i == 0) 1.1f else 1f), maxLines = 1)
        }
    }
}

@Composable
fun PaginaMeteo(sm: Summary?, marine: List<RigaGiorno>, foot: String) {
    ScalingLazyColumn(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally) {
        item {
            Row(verticalAlignment = Alignment.CenterVertically) {
                val t = sm?.temp
                val h = sm?.hum
                Text(if (t != null) "${t.roundToInt()}°" else "--", fontSize = 26.sp, fontWeight = FontWeight.Bold, color = if (t != null) tempColor(t) else C_GRAY)
                Text("   ", fontSize = 12.sp)
                Text(if (h != null) "${h.roundToInt()}%" else "--", fontSize = 20.sp, fontWeight = FontWeight.Bold, color = if (h != null) humColor(h) else C_GRAY)
            }
        }
        item { Text("MARE · 7 giorni", fontSize = 10.sp, color = C_GRAY) }
        item { Intestazione("", "vento", "raff.", "onda", "mm") }
        if (marine.isEmpty()) item { Text("Dati non disponibili", fontSize = 12.sp, color = C_WHITE) }
        items(marine) { RigaTabella(it) }
        item { Foot(foot) }
    }
}

@Composable
fun PaginaPrevisioni(prev: List<RigaGiorno>, foot: String) {
    ScalingLazyColumn(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally) {
        item { Text("PREVISIONI · 7 giorni", fontSize = 10.sp, color = C_GRAY) }
        item { Intestazione("", "cielo", "min/max", "umid.", "pioggia") }
        if (prev.isEmpty()) item { Text("Dati non disponibili", fontSize = 12.sp, color = C_WHITE) }
        items(prev) { RigaTabella(it, 11) }
        item { Foot(foot) }
    }
}
