package it.mareggio

import android.app.Activity
import android.app.PendingIntent
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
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

class CurvaActivity : Activity() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        val radice = FrameLayout(this).apply { setBackgroundColor(Color.parseColor("#0A1A22")) }
        val colonna = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(14), dp(10), dp(14), dp(10))
        }
        radice.addView(
            colonna,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        )

        val titolo = TextView(this).apply {
            text = "MAREA"
            setTextColor(Color.parseColor("#8FA9B0"))
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
        }
        val immagine = ImageView(this).apply {
            adjustViewBounds = true
            scaleType = ImageView.ScaleType.FIT_CENTER
        }
        val orari = TextView(this).apply {
            setTextColor(Color.WHITE)
            textSize = 15f
            gravity = Gravity.CENTER
            text = "Carico i dati..."
        }
        val legenda = TextView(this).apply {
            textSize = 12f
            gravity = Gravity.CENTER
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
            text = sb
            setTextColor(Color.parseColor("#B8D4E0"))
        }

        colonna.addView(titolo)
        colonna.addView(
            immagine,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
                .apply { topMargin = dp(6); bottomMargin = dp(8) }
        )
        colonna.addView(orari)
        colonna.addView(
            legenda,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT)
                .apply { topMargin = dp(6) }
        )
        setContentView(radice)

        scope.launch {
            val s = withContext(Dispatchers.IO) { SnapshotRiquadri.ottieni(this@CurvaActivity) }
            if (s == null) {
                orari.text = "Dati non disponibili"
                return@launch
            }
            val bmp = withContext(Dispatchers.Default) { disegnaCurva(s, 900, 260) }
            immagine.setImageBitmap(bmp)

            val ora = System.currentTimeMillis()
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
        }
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }
}
