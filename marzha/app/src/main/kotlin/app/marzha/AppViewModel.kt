package app.marzha

import android.app.Application
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.room.withTransaction
import app.marzha.core.ApiException
import app.marzha.core.CampaignLine
import app.marzha.core.NEW_RULES_DATE
import app.marzha.core.Tariffs
import app.marzha.core.CostsSheet
import app.marzha.core.Supply
import app.marzha.core.SupplyItem
import app.marzha.core.CategoryStat
import app.marzha.core.OzonClient
import app.marzha.core.ClusterPlan
import app.marzha.core.buildClusterPlan
import app.marzha.core.EconSettings
import app.marzha.core.FeeClass
import app.marzha.core.Expense
import app.marzha.core.MOSCOW
import app.marzha.core.Product
import app.marzha.core.Report
import app.marzha.core.StockReport
import app.marzha.core.UnitCost
import app.marzha.core.buildReport
import app.marzha.core.buildStockReport
import app.marzha.core.campaigns
import app.marzha.core.demoData
import app.marzha.core.describeError
import app.marzha.bg.Background
import app.marzha.bg.MarzhaWidget
import app.marzha.bg.SyncGate
import app.marzha.data.Db
import app.marzha.data.Profiles
import app.marzha.data.SupplyItemE
import app.marzha.data.Store
import app.marzha.data.Sync
import app.marzha.data.toCore
import app.marzha.data.toE
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.time.LocalDate

enum class Period(val title: String) {
    TODAY("Сегодня"), YESTERDAY("Вчера"), D7("7 дней"), D30("30 дней"), MONTH("Этот месяц"), PREV_MONTH("Прошлый месяц"),
    CUSTOM("Свой период");

    /**
     * Границы периода. «7 дней» и «30 дней» — полные дни до вчера включительно, как в недельном отчёте.
     * Для своего периода границы хранит модель экрана, здесь — запасной вариант.
     */
    fun range(today: LocalDate): Pair<LocalDate, LocalDate> = when (this) {
        TODAY -> today to today
        YESTERDAY -> today.minusDays(1) to today.minusDays(1)
        D7 -> today.minusDays(7) to today.minusDays(1)
        D30 -> today.minusDays(30) to today.minusDays(1)
        MONTH -> today.withDayOfMonth(1) to today
        PREV_MONTH -> today.minusMonths(1).withDayOfMonth(1) to today.withDayOfMonth(1).minusDays(1)
        CUSTOM -> today.minusDays(7) to today.minusDays(1)
    }
}

/** Сколько дней периода загружено из Ozon. */
data class Coverage(val loaded: Int, val total: Int, val firstMissing: LocalDate?) {
    val complete: Boolean get() = loaded >= total
}

/** Начисления Ozon за период по видам — для экрана проверки. */
data class TypeLine(val name: String, val cls: FeeClass, val amount: Double, val count: Int)

class AppViewModel(app: Application) : AndroidViewModel(app) {
    private val profilesStore = Profiles(app)

    // Всё ниже относится к текущему кабинету и подменяется при переключении.
    private var store = Store(app, profilesStore.current().prefsName)
    private var db = Db.get(app, profilesStore.current().dbName)
    private var dao = db.dao()
    private var sync = Sync(db, store)

    /** Номер «поколения» кабинета: загрузка, начатая в другом кабинете, не трогает экран текущего. */
    private var generation = 0

    var profiles by mutableStateOf(profilesStore.list())
        private set
    var profile by mutableStateOf(profilesStore.current())
        private set

    /** Сколько дней истории грузим при первом подключении. */
    private val initialDays = 35L

    var connected by mutableStateOf(store.hasKeys || store.demo)
        private set
    var demo by mutableStateOf(store.demo)
        private set
    var period by mutableStateOf(Period.D7)
        private set
    var report by mutableStateOf<Report?>(null)
        private set
    var stockReport by mutableStateOf<StockReport?>(null)
        private set
    var campaignLines by mutableStateOf<List<CampaignLine>>(emptyList())
        private set
    var costs by mutableStateOf<Map<Long, UnitCost>>(emptyMap())
        private set
    var expenses by mutableStateOf<List<Expense>>(emptyList())
        private set
    var settings by mutableStateOf(store.settings)
        private set
    var syncing by mutableStateOf(false)
        private set
    var syncStatus by mutableStateOf("")
        private set
    var error by mutableStateOf<String?>(null)
    var historyFrom by mutableStateOf(store.historyFrom)
        private set

    /** Итог последней загрузки одной строкой. */
    var lastResult by mutableStateOf<String?>(null)
        private set
    var lastSync by mutableStateOf(store.lastSync)
        private set
    var clientId by mutableStateOf(store.clientId)
        private set
    var hasPerf by mutableStateOf(store.hasPerf)
        private set
    var theme by mutableStateOf(profilesStore.theme)
        private set

    /** Автообновление в фоне, минут; 0 — выключено. */
    var autoSyncMinutes by mutableStateOf(profilesStore.autoSyncMinutes)
        private set

    fun chooseAutoSync(minutes: Int) {
        profilesStore.autoSyncMinutes = minutes
        autoSyncMinutes = minutes
        Background.schedule(getApplication(), minutes)
    }

    /** Возврат в приложение: подхватываем то, что загрузил фон, и запускаем фон, если он ещё не запланирован. */
    fun onResume() {
        lastSync = store.lastSync
        historyFrom = store.historyFrom
        if (connected) recompute()
        MarzhaWidget.refreshAll(getApplication())
    }

    fun chooseTheme(name: String) {
        profilesStore.theme = name
        theme = name
    }

    /** Переключает приложение на другой кабинет: свои ключи, настройки и данные. */
    fun switchProfile(id: Int) {
        if (id == profile.id && profiles.any { it.id == id }) return
        profilesStore.currentId = id
        openCurrent()
    }

    /** Новый кабинет: откроется экран подключения ключа Ozon. */
    fun addProfile(name: String) {
        val p = profilesStore.add(name)
        profilesStore.currentId = p.id
        openCurrent()
    }

    fun renameProfile(id: Int, name: String) {
        profilesStore.rename(id, name)
        profiles = profilesStore.list()
        profile = profilesStore.current()
    }

    /** Удаляет кабинет и всё, что о нём хранится на телефоне. Последний кабинет не удаляется — только очищается. */
    fun deleteProfile(id: Int) {
        if (profiles.size <= 1) {
            logout()
            return
        }
        val wasCurrent = id == profile.id
        viewModelScope.launch {
            if (wasCurrent) {
                generation++
                recomputeJob?.cancel()
            }
            withContext(Dispatchers.IO) { profilesStore.remove(id) }
            if (wasCurrent) openCurrent() else profiles = profilesStore.list()
        }
    }

    /** Подключает объекты текущего кабинета и заново читает всё его состояние. */
    private fun openCurrent() {
        generation++
        recomputeJob?.cancel()
        val p = profilesStore.current()
        val app = getApplication<Application>()
        store = Store(app, p.prefsName)
        db = Db.get(app, p.dbName)
        dao = db.dao()
        sync = Sync(db, store)
        profiles = profilesStore.list()
        profile = p
        connected = store.hasKeys || store.demo
        demo = store.demo
        settings = store.settings
        historyFrom = store.historyFrom
        lastSync = store.lastSync
        clientId = store.clientId
        hasPerf = store.hasPerf
        syncing = false
        syncStatus = ""
        error = null
        lastResult = null
        report = null
        stockReport = null
        campaignLines = emptyList()
        costs = emptyMap()
        expenses = emptyList()
        loadedDays = emptySet()
        coverage = null
        typeLines = emptyList()
        clusterPlan = null
        recentReport = null
        supplies = emptyList()
        calcBaseReport = null
        categories = emptyList()
        categoriesError = null
        calcCategory = null
        if (connected) {
            recompute()
            if (!demo && System.currentTimeMillis() - store.lastSync > 3 * 3600_000L) sync()
        }
    }

    private var recomputeJob: Job? = null

    /** Границы своего периода. */
    var customFrom by mutableStateOf(LocalDate.now(MOSCOW).minusDays(14))
        private set
    var customTo by mutableStateOf(LocalDate.now(MOSCOW).minusDays(1))
        private set

    /** Дни, за которые начисления загружены. */
    var loadedDays by mutableStateOf<Set<String>>(emptySet())
        private set
    var coverage by mutableStateOf<Coverage?>(null)
        private set
    var typeLines by mutableStateOf<List<TypeLine>>(emptyList())
        private set

    /** Отчёт за последние 30 дней — источник средних для калькулятора. */
    var recentReport by mutableStateOf<Report?>(null)
        private set

    /** Поставки FBO: создано, едет, принято. */
    var supplies by mutableStateOf<List<Supply>>(emptyList())
        private set

    /** Отчёт с 1 декабря 2026 (без баллов Ozon) — для калькулятора, если продажи по новым правилам уже есть. */
    var calcBaseReport by mutableStateOf<Report?>(null)
        private set

    /** Таблица себестоимости, расходов и настроек (Excel) — для переноса на другое устройство и как шаблон. */
    suspend fun exportCosts(): ByteArray = withContext(Dispatchers.IO) {
        CostsSheet.build(
            dao.products().map { it.toCore() }.filter { it.offerId.isNotEmpty() || it.name.isNotEmpty() },
            dao.costs().associate { it.sku to it.toCore() },
            dao.expenses().map { it.toCore() },
            store.settings,
        )
    }

    /** Итог загрузки таблицы — для сообщения пользователю. */
    class ImportResult(val costs: Int, val unknown: List<String>, val expenses: Int, val settings: Boolean, val error: String? = null)

    /**
     * Загружает таблицу: себестоимость заменяется у найденных товаров, остальные не трогаются;
     * расходы с тем же названием обновляются, новые добавляются; настройки — если в файле есть их лист.
     */
    suspend fun importCosts(bytes: ByteArray): ImportResult = withContext(Dispatchers.IO) {
        try {
            val products = dao.products().map { it.toCore() }
            val r = CostsSheet.parse(bytes, products, store.settings)
            if (r.costs.isEmpty() && r.expenses.isNullOrEmpty() && r.settings == null) {
                return@withContext ImportResult(0, r.unknown, 0, false, "В файле не нашлось ни одной суммы себестоимости. Нужны столбцы «Артикул» или «SKU» и «Закупка».")
            }
            db.withTransaction {
                dao.putCosts(r.costs.map { (sku, c) -> c.toE(sku) })
                r.expenses?.let { list ->
                    val existing = dao.expenses().associateBy { it.name.trim().lowercase() }
                    dao.putExpenses(list.map { e -> e.copy(id = existing[e.name.trim().lowercase()]?.id ?: 0).toE() })
                }
            }
            r.settings?.let { st ->
                withContext(Dispatchers.Main) { saveSettings(st) }
            }
            ImportResult(r.costs.size, r.unknown, r.expenses?.size ?: 0, r.settings != null)
        } catch (e: Exception) {
            ImportResult(0, emptyList(), 0, false, "Не удалось прочитать файл: ${e.message ?: e}. Нужен .xlsx или .csv.")
        }.also { withContext(Dispatchers.Main) { recompute() } }
    }

    /** Поля калькулятора нового товара: текст как введён, чтобы не мешать набирать «12,». */
    val calcFields = androidx.compose.runtime.mutableStateMapOf<String, String>()

    /** Выбранная категория рынка и список категорий из аналитики Ozon. */
    var calcCategory by mutableStateOf<CategoryStat?>(null)
    var categories by mutableStateOf<List<CategoryStat>>(emptyList())
        private set
    var categoriesLoading by mutableStateOf(false)
        private set
    var categoriesError by mutableStateOf<String?>(null)
        private set

    /** Загружает категории рынка. Нужна подписка Premium Pro — без неё Ozon ответит отказом. */
    fun loadCategories() {
        if (categoriesLoading) return
        if (demo) {
            categories = demoCategories
            categoriesError = null
            return
        }
        categoriesLoading = true
        categoriesError = null
        val gen = generation
        val store = store
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching { OzonClient(store.clientId, store.apiKey).categories() }
            }
            if (gen != generation) return@launch
            categoriesLoading = false
            result.onSuccess {
                categories = it
                if (it.isEmpty()) categoriesError = "Ozon не вернул ни одной категории."
            }.onFailure { e ->
                categoriesError = if (e is ApiException && (e.code == 403 || e.code == 401 || e.code == 400))
                    "Аналитика категорий доступна только с подпиской Ozon Premium Pro. Без неё калькулятор работает — введите среднюю цену и выкуп вручную."
                else describeError(e)
            }
        }
    }

    private val demoCategories = listOf(
        CategoryStat("1", "Перчатки и варежки женские", 412_000_000.0, 0.18, 310_000.0, 1290.0, 0.76, 1840.0, 0.21),
        CategoryStat("2", "Носки женские", 655_000_000.0, 0.07, 720_000.0, 910.0, 0.84, 3120.0, 0.17),
        CategoryStat("3", "Шапки женские", 298_000_000.0, 0.24, 160_000.0, 1860.0, 0.71, 2210.0, 0.26),
        CategoryStat("4", "Шарфы и снуды", 121_000_000.0, -0.04, 58_000.0, 2080.0, 0.69, 1430.0, 0.31),
        CategoryStat("5", "Варежки детские", 64_000_000.0, 0.31, 61_000.0, 1040.0, 0.81, 690.0, 0.38),
    )

    /** План поставок по кластерам; null — Ozon не отдал разбивку. */
    var clusterPlan by mutableStateOf<ClusterPlan?>(null)
        private set

    /** Границы выбранного периода. */
    fun range(): Pair<LocalDate, LocalDate> = if (period == Period.CUSTOM) customFrom to customTo else period.range(today())

    fun chooseCustom(from: LocalDate, to: LocalDate) {
        val today = today()
        customFrom = minOf(from, to).coerceAtMost(today)
        customTo = maxOf(from, to).coerceAtMost(today)
        period = Period.CUSTOM
        recompute()
    }

    fun today(): LocalDate = LocalDate.now(MOSCOW)

    init {
        Background.schedule(app, profilesStore.autoSyncMinutes)
        if (connected) {
            recompute()
            // Данные старше трёх часов обновляем сами при запуске.
            if (!demo && System.currentTimeMillis() - store.lastSync > 3 * 3600_000L) sync()
        }
    }

    fun choosePeriod(p: Period) {
        period = p
        recompute()
    }

    /** Пересчитывает отчёты из локальной базы. */
    fun recompute() {
        recomputeJob?.cancel()
        val gen = generation
        val dao = dao
        val store = store
        recomputeJob = viewModelScope.launch {
            val today = today()
            val (from, to) = range()
            val recentFrom = today.minusDays(30)
            val recentTo = today.minusDays(1)
            val loadFrom = minOf(from, recentFrom).toString()
            val result = withContext(Dispatchers.IO) {
                val products = dao.products().associate { it.sku to it.toCore() }
                val costMap = dao.costs().associate { it.sku to it.toCore() }
                val exp = dao.expenses().map { it.toCore() }
                val fin = dao.fin(loadFrom, today.toString()).map { it.toCore() }
                // Ставки по тарифу — из продаж за 90 дней до 1 декабря 2026: по ним декабрь приводится к вашей цене.
                val newRules = LocalDate.parse(NEW_RULES_DATE)
                val tariffs = Tariffs.learn(dao.fin(newRules.minusDays(90).toString(), newRules.minusDays(1).toString()).map { it.toCore() })
                val orders = dao.orders(loadFrom, today.toString()).map { it.toCore() }
                val s = store.settings
                val loaded = if (demo) emptySet() else dao.loadedDays().toSet()
                val rep = buildReport(from, to, fin, orders, products, costMap, exp, s, tariffs)
                val recent = buildReport(recentFrom, recentTo, fin, orders, products, costMap, exp, s, tariffs)
                // Скорость продаж — по загруженным дням, иначе пропуски в истории занижают её.
                val recentLoaded = if (demo) null else countDays(recentFrom, recentTo) { it in loaded }
                val stock = buildStockReport(dao.stocks().map { it.toCore() }, recent, products, costMap, s, recentLoaded?.coerceAtLeast(1))
                val ads = campaigns(dao.ads(from.toString(), to.toString()).map { it.toCore() }, from, to)
                val clusterRows = dao.clusterStocks().map { it.toCore() }
                val itemsBySupply = dao.supplyItems().groupBy { it.supplyId }
                val supplyList = dao.supplies().map { e ->
                    e.toCore(itemsBySupply[e.supplyId].orEmpty().map { SupplyItem(it.sku, it.offerId, it.name, it.qty) })
                }
                // С 1 декабря 2026 Ozon не начисляет баллы за скидки — для калькулятора берём продажи по новым правилам.
                val calcFrom = maxOf(newRules, recentFrom)
                val calcBase = if (!recentTo.isBefore(calcFrom)) buildReport(calcFrom, recentTo, fin, orders, products, costMap, exp, s, tariffs) else null
                val plan = if (clusterRows.isEmpty()) null else buildClusterPlan(clusterRows, recent, products, s)
                val types = dao.accTypes(from.toString(), to.toString())
                    .groupBy { it.name }
                    .map { (name, rows) ->
                        TypeLine(
                            name, runCatching { FeeClass.valueOf(rows.first().cls) }.getOrDefault(FeeClass.OTHER),
                            rows.sumOf { it.amount }, rows.sumOf { it.count },
                        )
                    }
                    .sortedByDescending { kotlin.math.abs(it.amount) }
                // Сегодняшний день всегда неполный, его в покрытие не считаем.
                val last = minOf(to, today.minusDays(1))
                val cov = if (demo || last.isBefore(from)) null else {
                    var first: LocalDate? = null
                    val n = countDays(from, last) { d -> (d in loaded).also { ok -> if (!ok && first == null) first = LocalDate.parse(d) } }
                    Coverage(n, countDays(from, last) { true }, first)
                }
                Computed(rep, stock, ads, costMap, exp, loaded, cov, types, plan, recent, supplyList, calcBase)
            }
            if (gen != generation) return@launch
            loadedDays = result.loaded
            coverage = result.coverage
            typeLines = result.types
            clusterPlan = result.plan
            recentReport = result.recent
            supplies = result.supplies
            calcBaseReport = result.calcBase?.takeIf { it.total.netQty > 0 }
            report = result.report
            stockReport = result.stock
            campaignLines = result.ads
            costs = result.costs
            expenses = result.expenses
        }
    }

    private class Computed(
        val report: Report, val stock: StockReport, val ads: List<CampaignLine>,
        val costs: Map<Long, UnitCost>, val expenses: List<Expense>,
        val loaded: Set<String>, val coverage: Coverage?, val types: List<TypeLine>,
        val plan: ClusterPlan?, val recent: Report,
        val supplies: List<Supply>, val calcBase: Report?,
    )

    private fun countDays(from: LocalDate, to: LocalDate, ok: (String) -> Boolean): Int {
        var n = 0
        var d = from
        while (!d.isAfter(to)) {
            if (ok(d.toString())) n++
            d = d.plusDays(1)
        }
        return n
    }

    /** Догружает недостающие дни выбранного периода. */
    fun loadPeriod() = sync(range().first)

    /** Загружает данные из Ozon. [from] — с какого дня нужна история; по умолчанию как уже загружено. */
    fun sync(from: LocalDate? = null) {
        if (syncing || !connected) return
        if (demo) {
            recompute()
            return
        }
        val today = today()
        // С какого дня нужна история: запрошенный, иначе уже выбранная глубина, иначе 35 дней.
        val want = minOf(from ?: today, store.historyFrom ?: today.minusDays(initialDays))
        syncing = true
        error = null
        syncStatus = "Подключаемся к Ozon…"
        val gen = generation
        val sync = sync
        val store = store
        viewModelScope.launch {
            var lastShown = 0L
            try {
                if (SyncGate.mutex.isLocked) syncStatus = "Уже обновляется в фоне — подождите…"
                val result = SyncGate.mutex.withLock {
                  withContext(Dispatchers.IO) {
                    sync.run(want, today) { msg ->
                        viewModelScope.launch {
                            // Пока грузился этот кабинет, пользователь мог переключиться на другой.
                            if (gen != generation) return@launch
                            syncStatus = msg
                            // Показываем цифры по мере загрузки, но не чаще раза в несколько секунд.
                            val now = System.currentTimeMillis()
                            if (syncing && now - lastShown > 4000) {
                                lastShown = now
                                recompute()
                            }
                        }
                    }
                  }
                }
                MarzhaWidget.refreshAll(getApplication())
                if (gen != generation) return@launch
                error = result.warning
                lastResult = when {
                    result.daysFailed.isEmpty() -> "Готово: загружено дней — ${result.daysLoaded}."
                    else -> "Загружено дней — ${result.daysLoaded}, не загрузилось — ${result.daysFailed.size}."
                }
            } catch (e: Exception) {
                if (gen == generation) error = describeError(e)
            } finally {
                if (gen != generation) return@launch
                syncing = false
                syncStatus = ""
                historyFrom = store.historyFrom
                lastSync = store.lastSync
                recompute()
            }
        }
    }

    /** Проверяет ключ в Ozon и, если он рабочий, сохраняет и запускает первую загрузку. */
    fun connect(id: String, key: String, name: String = "", onResult: (String?) -> Unit) {
        viewModelScope.launch {
            val err = withContext(Dispatchers.IO) {
                try {
                    sync.check(id, key)
                    null
                } catch (e: Exception) {
                    describeError(e)
                }
            }
            if (err == null) {
                // Другой кабинет или выход из демо — старые данные не должны смешиваться с новыми.
                if (demo || (store.clientId.isNotEmpty() && store.clientId != id.trim())) withContext(Dispatchers.IO) { wipeData() }
                store.demo = false
                demo = false
                store.clientId = id
                store.apiKey = key
                clientId = store.clientId
                if (name.isNotBlank()) renameProfile(profile.id, name)
                connected = true
                sync()
            }
            onResult(err)
        }
    }

    fun savePerformanceKeys(id: String, secret: String) {
        store.perfId = id
        store.perfSecret = secret
        hasPerf = store.hasPerf
        if (hasPerf) sync()
    }

    /** Демо-кабинет: всё работает без ключа, на выдуманных данных. */
    fun startDemo() {
        viewModelScope.launch {
            val today = today()
            withContext(Dispatchers.IO) {
                wipeData()
                val d = demoData(today)
                db.withTransaction {
                    dao.putProducts(d.products.map { it.toE() })
                    dao.putCosts(d.costs.map { (sku, c) -> c.toE(sku) })
                    dao.putFin(d.fin.map { it.toE() })
                    dao.putOrders(d.orders.map { it.toE() })
                    dao.putStocks(d.stocks.map { it.toE() })
                    dao.putExpenses(d.expenses.map { it.toE() })
                    dao.putAds(d.ads.map { it.toE() })
                    dao.putClusterStocks(d.clusters.map { it.toE() })
                    dao.putSupplies(d.supplies.map { it.toE() })
                    dao.putSupplyItems(d.supplies.flatMap { s -> s.items.map { SupplyItemE(s.supplyId, it.sku, it.offerId, it.name, it.qty) } })
                }
            }
            store.demo = true
            store.historyFrom = today.minusDays(62)
            store.lastSync = System.currentTimeMillis()
            demo = true
            historyFrom = store.historyFrom
            lastSync = store.lastSync
            connected = true
            recompute()
        }
    }

    private fun wipeData() {
        db.clearAllTables()
        store.historyFrom = null
        store.lastSync = 0
    }

    /** Выход: стирает ключи и все загруженные данные кабинета. Если кабинетов несколько — кабинет удаляется. */
    fun logout() {
        if (profiles.size > 1) {
            deleteProfile(profile.id)
            return
        }
        viewModelScope.launch {
            recomputeJob?.cancel()
            withContext(Dispatchers.IO) { wipeData() }
            store.clear()
            connected = false
            demo = false
            report = null
            stockReport = null
            campaignLines = emptyList()
            costs = emptyMap()
            expenses = emptyList()
            clusterPlan = null
            settings = store.settings
            historyFrom = null
            lastResult = null
            lastSync = 0
            clientId = ""
            hasPerf = false
            error = null
        }
    }

    fun saveCost(skus: Collection<Long>, cost: UnitCost) {
        viewModelScope.launch {
            withContext(Dispatchers.IO) {
                dao.putCosts(skus.map { cost.toE(it) })
            }
            recompute()
        }
    }

    fun saveExpense(e: Expense) {
        viewModelScope.launch {
            withContext(Dispatchers.IO) { dao.putExpense(e.toE()) }
            recompute()
        }
    }

    fun deleteExpense(id: Long) {
        viewModelScope.launch {
            withContext(Dispatchers.IO) { dao.deleteExpense(id) }
            recompute()
        }
    }

    fun saveSettings(s: EconSettings) {
        store.settings = s
        settings = s
        recompute()
    }

    fun product(sku: Long): Product? = report?.lines?.firstOrNull { it.sku == sku }?.product
        ?: stockReport?.lines?.firstOrNull { it.sku == sku }?.product
}
