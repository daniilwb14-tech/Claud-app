package app.marzha.bg

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.widget.RemoteViews
import app.marzha.MainActivity
import app.marzha.R
import app.marzha.core.MOSCOW
import app.marzha.core.NEW_RULES_DATE
import app.marzha.core.Tariffs
import app.marzha.core.normalizeNewRules
import app.marzha.data.toCore
import app.marzha.data.Db
import app.marzha.data.Profiles
import app.marzha.data.Store
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.text.DecimalFormat
import java.text.DecimalFormatSymbols
import java.text.SimpleDateFormat
import java.time.LocalDate
import java.util.Date
import java.util.Locale

/** Цифры для виджета: сегодня и вчера целиком. */
data class WidgetData(
    val profile: String,
    val ordered: Int, val orderedSum: Double,
    val sold: Int, val soldSum: Double,
    val orderedYesterday: Int, val soldYesterday: Int,
    /** Заказы вчера к этому же времени; null — почасовых данных за вчера нет (тогда сравниваем с полным днём). */
    val orderedYesterdayByNow: Int?,
    /** Время, к которому сравниваем, «14:30». */
    val now: String,
    val lastSync: Long,
    val connected: Boolean,
)

/**
 * Виджет «Маржа»: заказано и выкуплено за сегодня, изменение к вчерашнему дню и кнопка «Обновить».
 * Цифры берутся из базы текущего кабинета; свежими их делает фоновая загрузка.
 */
class MarzhaWidget : AppWidgetProvider() {
    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) {
        val pending = goAsync()
        scope.launch {
            try {
                render(context, manager, ids, load(context), updating = false)
            } finally {
                pending.finish()
            }
        }
    }

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == ACTION_REFRESH) {
            refreshAll(context, updating = true)
            Background.syncNow(context)
            return
        }
        super.onReceive(context, intent)
    }

    companion object {
        const val ACTION_REFRESH = "app.marzha.WIDGET_REFRESH"
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        private val symbols = DecimalFormatSymbols(Locale("ru")).apply { groupingSeparator = '\u00A0'; minusSign = '−' }

        /** Перерисовать все виджеты. [updating] — показать «обновляется…». */
        fun refreshAll(context: Context, updating: Boolean = false) {
            val manager = AppWidgetManager.getInstance(context)
            val ids = manager.getAppWidgetIds(ComponentName(context, MarzhaWidget::class.java))
            if (ids.isEmpty()) return
            scope.launch { render(context, manager, ids, load(context), updating) }
        }

        suspend fun load(context: Context): WidgetData {
            val profiles = Profiles(context)
            val p = profiles.current()
            val store = Store(context, p.prefsName)
            val dao = Db.get(context, p.dbName).dao()
            val today = LocalDate.now(MOSCOW)
            val yesterday = today.minusDays(1)
            val orders = dao.orders(yesterday.toString(), today.toString())
            // Декабрьские продажи — по вашей цене, как в приложении (ставки по тарифу из продаж до 1 декабря).
            val newRules = LocalDate.parse(NEW_RULES_DATE)
            val tariffs = Tariffs.learn(dao.fin(newRules.minusDays(90).toString(), newRules.minusDays(1).toString()).map { it.toCore() })
            val fin = normalizeNewRules(dao.fin(yesterday.toString(), today.toString()).map { it.toCore() }, tariffs)
            fun o(d: LocalDate) = orders.filter { it.date == d.toString() }
            val clock = java.time.LocalTime.now(MOSCOW)
            val nowSlot = (clock.hour * 60 + clock.minute) / 10
            val ySlots = dao.orderSlots(yesterday.toString(), yesterday.toString())
            fun f(d: LocalDate) = fin.filter { it.date == d.toString() && it.sku != 0L }
            return WidgetData(
                profile = p.name,
                ordered = o(today).sumOf { it.orderedQty }, orderedSum = o(today).sumOf { it.orderedSum },
                sold = f(today).sumOf { it.soldQty - it.returnQty }, soldSum = f(today).sumOf { it.sales + it.returns },
                orderedYesterday = o(yesterday).sumOf { it.orderedQty },
                orderedYesterdayByNow = if (ySlots.isEmpty()) null else ySlots.filter { it.slot <= nowSlot }.sumOf { it.qty },
                now = "%02d:%02d".format(clock.hour, clock.minute),
                soldYesterday = f(yesterday).sumOf { it.soldQty - it.returnQty },
                lastSync = store.lastSync,
                connected = store.hasKeys || store.demo,
            )
        }

        private fun qty(n: Int) = DecimalFormat("#,##0", symbols).format(n)
        private fun rub(v: Double) = when {
            kotlin.math.abs(v) >= 1_000_000 -> DecimalFormat("#,##0.0", symbols).format(v / 1_000_000) + " млн ₽"
            kotlin.math.abs(v) >= 10_000 -> DecimalFormat("#,##0", symbols).format(v / 1000) + " тыс ₽"
            else -> DecimalFormat("#,##0", symbols).format(v) + " ₽"
        }

        /** «▲ 12% · вчера к 14:30: 812». [label] — с чем сравниваем. */
        private fun delta(now: Int, before: Int, label: String): String = when {
            before <= 0 -> if (now > 0) "$label: 0" else ""
            else -> {
                val pct = (now - before) * 100.0 / before
                (if (pct >= 0) "▲ " else "▼ ") + DecimalFormat("0", symbols).format(kotlin.math.abs(pct)) + "% · $label: ${qty(before)}"
            }
        }

        private fun render(context: Context, manager: AppWidgetManager, ids: IntArray, d: WidgetData, updating: Boolean) {
            val views = RemoteViews(context.packageName, R.layout.widget)
            views.setTextViewText(R.id.w_title, "${d.profile} · сегодня")
            views.setTextViewText(
                R.id.w_updated,
                when {
                    updating -> "Обновляется…"
                    !d.connected -> "Откройте приложение и подключите Ozon"
                    d.lastSync > 0 -> "обновлено " + SimpleDateFormat("HH:mm", Locale("ru")).format(Date(d.lastSync))
                    else -> "ещё не обновлялось"
                },
            )
            views.setTextViewText(R.id.w_orders, "${qty(d.ordered)} шт")
            views.setTextViewText(R.id.w_orders_sum, rub(d.orderedSum))
            // Заказы — к вчерашнему дню на это же время; если почасовых данных нет — к вчерашнему дню целиком.
            views.setTextViewText(
                R.id.w_orders_delta,
                d.orderedYesterdayByNow?.let { delta(d.ordered, it, "вчера к ${d.now}") } ?: delta(d.ordered, d.orderedYesterday, "вчера за день"),
            )
            views.setTextViewText(R.id.w_sold, "${qty(d.sold)} шт")
            views.setTextViewText(R.id.w_sold_sum, rub(d.soldSum))
            // У выкупов Ozon даёт только дату начисления, без времени — сравниваем с вчерашним днём целиком.
            views.setTextViewText(R.id.w_sold_delta, delta(d.sold, d.soldYesterday, "вчера за день"))

            val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            val refresh = Intent(context, MarzhaWidget::class.java).setAction(ACTION_REFRESH)
            views.setOnClickPendingIntent(R.id.w_refresh, PendingIntent.getBroadcast(context, 1, refresh, flags))
            val open = Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            views.setOnClickPendingIntent(R.id.w_root, PendingIntent.getActivity(context, 2, open, flags))
            manager.updateAppWidget(ids, views)
        }
    }
}
