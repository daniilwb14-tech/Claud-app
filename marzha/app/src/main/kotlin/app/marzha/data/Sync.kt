package app.marzha.data

import androidx.room.withTransaction
import app.marzha.core.ApiException
import app.marzha.core.HttpTransport
import app.marzha.core.OzonClient
import app.marzha.core.PerformanceClient
import app.marzha.core.Product
import app.marzha.core.dayChunks
import app.marzha.core.inTransitBySku
import app.marzha.core.inTransitBySkuCluster
import app.marzha.core.describeError
import java.time.LocalDate

/** Итог загрузки. */
class SyncResult(
    /** Сколько дней начислений загружено в этот раз. */
    val daysLoaded: Int,
    /** Дни, которые не удалось загрузить. */
    val daysFailed: List<String>,
    /** Предупреждения о необязательных частях и причина сбоев. */
    val warning: String?,
)

/**
 * Загрузка данных из Ozon в локальную базу.
 *
 * Начисления тянутся по дням. Каждый день запоминается как загруженный сразу после успеха, поэтому
 * сбой на одном дне не останавливает остальные, а следующая загрузка докачивает только недостающее.
 * Три последних дня загружаются заново всегда: Ozon доначисляет задним числом.
 */
class Sync(private val db: Db, private val store: Store) {
    private val dao = db.dao()

    companion object {
        /**
         * Версия правил разбора начислений и заказов. 4 — «Досрочная выплата» снова считается расходом,
         * в заказах появился статус доставки. 5 — продажи с 1 декабря 2026 приводятся к вашей цене и тарифу,
         * «Пересчёт стоимости услуг» — отдельная статья; перезагружаются только дни с 1 декабря.
         */
        const val DATA_VERSION = 5

        /** Сколько последних дней заказов обновлять каждый раз: статусы «доставлен» и «отменён» приходят позже. */
        const val ORDER_REFRESH_DAYS = 21L
    }

    suspend fun run(wantFrom: LocalDate, today: LocalDate, progress: (String) -> Unit): SyncResult {
        val api = OzonClient(store.clientId, store.apiKey)
        val warnings = ArrayList<String>()

        progress("Товары…")
        val products = api.products()
        if (products.isNotEmpty()) dao.putProducts(products.map { it.toE() })

        progress("Остатки…")
        try {
            val res = api.stocks()
            // Строки по складам одного кластера сводим заранее: ключ таблицы — товар и кластер.
            // «Едет» здесь — из аналитики остатков; в конце загрузки его уточнят отгруженные поставки.
            val clusters = res.clusters.groupBy { it.sku to it.clusterId }.map { (_, l) -> l.reduce { a, b -> a + b } }
            db.withTransaction {
                dao.deleteStocks()
                dao.putStocks(res.stocks.map { it.toE() })
                // Аналитика может не ответить — тогда оставляем прошлую разбивку, а не стираем её.
                if (clusters.isNotEmpty()) {
                    dao.deleteClusterStocks()
                    dao.putClusterStocks(clusters.map { it.toE() })
                }
            }
            // Товары, которых нет в списке карточек (например, архивные), но есть на остатках.
            dao.addProducts(res.offers.map { (sku, offer) -> Product(sku, offer, offer).toE() })
        } catch (e: ApiException) {
            if (e.code == 401 || e.code == 403) throw e
            warnings += "Остатки не обновились: " + describeError(e)
        }

        // Правила разбора поменялись — старые дни пересчитаем, скачав заново.
        // С версии 4 на 5 поменялся только разбор декабря — перекачиваем дни с 1 декабря, остальное не трогаем.
        if (store.dataVersion == 4) {
            dao.clearLoadedDaysFrom(app.marzha.core.NEW_RULES_DATE)
            store.dataVersion = DATA_VERSION
        }
        val reloadAll = store.dataVersion < DATA_VERSION
        if (reloadAll) {
            dao.clearLoadedDays()
            // Сразу отмечаем: недогруженные дни и так докачаются потом, а полная перезагрузка нужна один раз.
            store.dataVersion = DATA_VERSION
        }

        // Какие дни нужно загрузить: всё, чего нет, плюс три последних дня.
        val have = dao.loadedDays().toSet()
        val days = ArrayList<LocalDate>()
        var d = wantFrom
        while (!d.isAfter(today)) {
            if (d.toString() !in have || !d.isBefore(today.minusDays(2))) days += d
            d = d.plusDays(1)
        }

        val types = api.feeTypes()
        val failed = ArrayList<String>()
        var firstError: String? = null
        var inARow = 0
        var loaded = 0
        // От новых дней к старым: свежие цифры появляются первыми.
        for ((i, day) in days.sortedDescending().withIndex()) {
            progress("Начисления: ${day.dayOfMonth}.${"%02d".format(day.monthValue)} (${i + 1} из ${days.size})")
            try {
                val (rows, typeTotals) = api.accruals(day, types)
                val key = day.toString()
                db.withTransaction {
                    dao.deleteFin(key, key)
                    dao.putFin(rows.map { it.toE() })
                    dao.deleteAccTypes(key)
                    dao.putAccTypes(typeTotals.map { AccTypeE(key, it.name, it.cls.name, it.amount, it.count) })
                    // Сегодняшний день неполный — его не отмечаем, он загрузится и в следующий раз.
                    if (day.isBefore(today)) dao.putLoadedDay(LoadedDayE(key, System.currentTimeMillis()))
                }
                loaded++
                inARow = 0
            } catch (e: Exception) {
                if (e is ApiException && (e.code == 401 || e.code == 403)) throw e
                failed += day.toString()
                if (firstError == null) firstError = describeError(e)
                // Если Ozon отказывает раз за разом, дальше нет смысла: остальное догрузится в следующий раз.
                if (++inARow >= 5) {
                    days.sortedDescending().drop(i + 1).forEach { failed += it.toString() }
                    break
                }
            }
        }
        if (failed.isNotEmpty()) {
            warnings += "Не загрузились начисления за ${failed.size} дн. Нажмите «Обновить», чтобы догрузить. Причина: $firstError"
        }
        store.historyFrom = minOf(store.historyFrom ?: wantFrom, wantFrom)

        // Заказы: новые дни и последние три недели (статусы доставки и отмены меняются). После смены правил — вся история.
        val orderDays = days.toSet() + (0..ORDER_REFRESH_DAYS).map { today.minusDays(it) } +
            if (reloadAll) generateSequence(wantFrom) { it.plusDays(1) }.takeWhile { !it.isAfter(today) }.toList() else emptyList()
        val ranges = dayChunks(orderDays.min(), today, 2).filter { (a, b) -> a in orderDays || b in orderDays }
        var ordersFailed = 0
        for ((i, r) in ranges.sortedByDescending { it.first }.withIndex()) {
            progress("Заказы: ${i + 1} из ${ranges.size}")
            try {
                val res = api.orders(r.first, r.second)
                db.withTransaction {
                    dao.deleteOrders(r.first.toString(), r.second.toString())
                    dao.putOrders(res.rows.map { it.toE() })
                    dao.deleteOrderSlots(r.first.toString(), r.second.toString())
                    dao.putOrderSlots(res.slots.map { OrderSlotE(it.date, it.slot, it.qty, it.sum) })
                }
                dao.addProducts(res.names.values.map { it.toE() })
            } catch (e: Exception) {
                if (e is ApiException && (e.code == 401 || e.code == 403)) throw e
                ordersFailed++
            }
        }
        if (ordersFailed > 0) warnings += "Часть заказов не загрузилась — ДРР и процент выкупа могут быть неточными."

        // Реклама по кампаниям — только если подключён Performance API.
        if (store.hasPerf) {
            progress("Реклама…")
            try {
                val perf = PerformanceClient(store.perfId, store.perfSecret)
                for ((a, b) in dayChunks(wantFrom, today, 30)) {
                    val rows = perf.daily(a, b)
                    db.withTransaction {
                        dao.deleteAds(a.toString(), b.toString())
                        dao.putAds(rows.map { it.toE() })
                    }
                }
            } catch (e: Exception) {
                warnings += "Статистика рекламных кампаний не загрузилась: " + describeError(e) +
                    " Расходы на рекламу в прибыли всё равно учтены — они берутся из начислений."
            }
        }
        // Поставки — в самом конце: у этих методов Ozon жёсткие лимиты, и они не должны задерживать основные цифры.
        // Не больше 3 попыток на запрос и полутора минут на всё; что не успели — догрузится при следующем обновлении.
        try {
            val supplyApi = OzonClient(store.clientId, store.apiKey, HttpTransport(attempts = 3))
            val r = supplyApi.supplies(today, deadline = System.currentTimeMillis() + 90_000, progress = progress)
            val supplies = r.supplies
            db.withTransaction {
                dao.deleteSupplies()
                dao.deleteSupplyItems()
                dao.putSupplies(supplies.map { it.toE() })
                dao.putSupplyItems(
                    supplies.flatMap { s ->
                        s.items.groupBy { it.sku }.map { (sku, l) -> SupplyItemE(s.supplyId, sku, l.first().offerId, l.first().name, l.sumOf { it.qty }) }
                    }
                )
                // «Едет» считаем по поставкам, только если состав всех едущих поставок загружен. Иначе — аналитика остатков.
                if (r.transitComplete) {
                    val bySku = inTransitBySku(supplies)
                    val byCluster = inTransitBySkuCluster(supplies)
                    val stocks = dao.stocks().map { it.toCore() }
                    dao.deleteStocks()
                    dao.putStocks(stocks.map { it.copy(inTransit = bySku[it.sku] ?: 0).toE() })
                    val clusters = dao.clusterStocks().map { it.toCore() }
                    if (clusters.isNotEmpty()) {
                        dao.deleteClusterStocks()
                        dao.putClusterStocks(clusters.map { it.copy(transit = byCluster[it.sku to it.clusterId] ?: 0).toE() })
                    }
                }
            }
            if (!r.transitComplete) warnings += "Ozon медленно отдаёт поставки — загрузили не все. «Едет на склад» пока взято из аналитики остатков; при следующем обновлении догрузится."
        } catch (e: Exception) {
            if (e is ApiException && e.code == 401) throw e
            warnings += "Поставки не загрузились (${describeError(e)}). «Едет на склад» взято из аналитики остатков."
        }

        store.lastSync = System.currentTimeMillis()
        return SyncResult(loaded, failed, warnings.joinToString("\n\n").ifEmpty { null })
    }

    /** Проверка ключа перед сохранением: бросает исключение, если Ozon его не принял. */
    fun check(clientId: String, apiKey: String) = OzonClient(clientId, apiKey).check()
}
