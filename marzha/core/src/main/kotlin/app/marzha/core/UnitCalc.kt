package app.marzha.core

import kotlin.math.max

/**
 * Входные данные калькулятора нового товара. Проценты — долями (0,2 = 20%).
 * Все суммы — на одну штуку.
 */
data class CalcInput(
    /** Ваша цена на Ozon — предельная цена товара (ПЦТ) в личном кабинете, ₽. */
    val price: Double = 0.0,
    /**
     * Дополнительная скидка Ozon покупателю — доля от вашей цены. Покупатель платит цена × (1 − скидка),
     * а Ozon возмещает скидку: уменьшает комиссию, а сверх неё доплачивает «Пересчётом стоимости услуг».
     * На ваш доход не влияет, только на налог с оплаты покупателя и на эквайринг.
     */
    val ozonDiscount: Double = 0.0,
    val purchase: Double = 0.0,
    val marking: Double = 0.0,
    val packaging: Double = 0.0,
    /** Доставка до склада Ozon и прочее на штуку, ₽. */
    val inbound: Double = 0.0,
    /** Комиссия Ozon по тарифу (ПП) от вашей цены. */
    val commission: Double = 0.0,
    /** Логистика до покупателя за доставленную штуку, ₽. */
    val logistics: Double = 0.0,
    /** Обратная логистика за невыкупленную штуку, ₽. */
    val returnLogistics: Double = 0.0,
    /** Доля выкупа заказов. */
    val buyout: Double = 0.8,
    /** ДРР от суммы заказов. */
    val drr: Double = 0.0,
    val acquiring: Double = 0.0,
    /** Хранение на штуку, ₽. */
    val storage: Double = 0.0,
    /** Доля цены, которую покрывают баллы и скидки Ozon: влияет только на налог «с оплаты клиента». */
    val ozonPoints: Double = 0.0,
    val taxPct: Double = 0.06,
    val taxBase: TaxBase = TaxBase.ALL,
    val manager: Double = 0.0,
    /** Ожидаемые заказы в день — для прогноза на месяц. */
    val ordersPerDay: Double = 0.0,
    /** На сколько дней продаж закупать первую партию. */
    val stockDays: Int = 30,
) {
    val cogs: Double get() = purchase + marking + packaging + inbound
}

/** Экономика одной проданной штуки. Расходы — отрицательные. */
data class CalcResult(
    /** Ваша цена (ПЦТ) — выручка, как в отчётах приложения. */
    val listPrice: Double,
    /** Выручка по вашей цене (равна [listPrice]). */
    val price: Double,
    /** Оплатит покупатель — «Сумма реализации» в начислениях Ozon. */
    val paid: Double,
    /** Сколько Ozon вернёт «Пересчётом стоимости услуг», когда его скидка больше комиссии по тарифу. */
    val recalc: Double,
    val commission: Double,
    val logistics: Double,
    /** Логистика туда и обратно за невыкупы, приходящаяся на одну выкупленную штуку. */
    val nonBuyout: Double,
    val ads: Double,
    val acquiring: Double,
    val storage: Double,
    val tax: Double,
    val manager: Double,
    val cogs: Double,
    /** При какой цене прибыль равна нулю; null — не выйти в ноль ни при какой цене. */
    val breakEvenPrice: Double?,
    /** При каком ДРР прибыль равна нулю. */
    val maxDrr: Double,
    val soldPerMonth: Double,
    /** Сколько денег нужно на первую партию. */
    val firstBatch: Double,
    val firstBatchUnits: Int,
) {
    val ozon: Double get() = commission + logistics + nonBuyout + ads + acquiring + storage
    val profit: Double get() = price + ozon + tax + manager + cogs
    val margin: Double get() = if (price > 0) profit / price else 0.0
    val roi: Double get() = if (cogs < 0) profit / -cogs else 0.0
    val monthProfit: Double get() = profit * soldPerMonth
    val monthRevenue: Double get() = price * soldPerMonth

    /** Вывод одной фразой. */
    val verdict: Verdict
        get() = when {
            price <= 0 -> Verdict.EMPTY
            profit < 0 -> Verdict.LOSS
            margin < 0.10 -> Verdict.THIN
            margin < 0.20 -> Verdict.OK
            else -> Verdict.GOOD
        }
}

enum class Verdict(val title: String, val text: String) {
    EMPTY("Введите цену", "Заполните цену и себестоимость — расчёт появится сразу."),
    LOSS("В минус", "При таких цифрах каждая продажа убыточна. Поднимите цену, снизьте ДРР или найдите закупку дешевле."),
    THIN("На грани", "Маржа меньше 10%: любой рост рекламы или логистики уведёт в минус. Запускать рискованно."),
    OK("Можно, но аккуратно", "Маржа 10–20%: товар окупается, но запаса прочности немного."),
    GOOD("Запускать", "Маржа больше 20%: хороший запас на рекламу, акции и рост логистики."),
}

/**
 * Юнит-экономика проданной штуки по правилам Ozon с 1 декабря 2026.
 *
 * Покупатель платит цена × (1 − скидка Ozon). Ozon берёт комиссию по формуле «максимум из ПЦТ × ПП × 1% и
 * ПЦТ × (ПП − доля скидки)», а если скидка больше комиссии — доплачивает излишек «Пересчётом стоимости услуг».
 * В итоге на руки всегда цена × (1 − ПП), как раньше с баллами: проверено на 13 тыс. продаж за декабрь.
 * Поэтому здесь выручка — ваша цена, комиссия — по тарифу, а скидка влияет только на налог с оплаты покупателя
 * и на эквайринг.
 *
 * Из каждого заказа выкупается доля [CalcInput.buyout]. Невыкупленный заказ стоит логистику туда и обратно,
 * товар возвращается на склад. Реклама платится со всех заказов, поэтому на выкупленную штуку приходится
 * ДРР × цена ÷ выкуп.
 */
fun calcUnit(i: CalcInput): CalcResult {
    fun profitAt(listPrice: Double, drr: Double): Double = unit(i.copy(price = listPrice, drr = drr)).profit
    val r = unit(i)
    // Безубыточная цена: прибыль растёт с ценой, ищем ноль делением пополам.
    val breakEven = run {
        var lo = 0.0
        var hi = maxOf(1000.0, i.price * 4, i.cogs * 20)
        if (profitAt(hi, i.drr) <= 0) null else {
            repeat(80) {
                val mid = (lo + hi) / 2
                if (profitAt(mid, i.drr) > 0) hi = mid else lo = mid
            }
            hi
        }
    }
    val b = i.buyout.coerceIn(0.05, 1.0)
    val adsFree = r.profit - r.ads
    return r.copy(
        breakEvenPrice = breakEven,
        maxDrr = if (i.price > 0) max(0.0, adsFree * b / i.price) else 0.0,
    )
}

private fun unit(i: CalcInput): CalcResult {
    val list = i.price
    val disc = i.ozonDiscount.coerceIn(0.0, 0.99)
    val paid = list * (1 - disc)
    val b = i.buyout.coerceIn(0.05, 1.0)
    val actualCommission = max(list * i.commission * 0.01, list * (i.commission - disc))
    // Возмещение: чтобы на руки вышло цена × (1 − ПП).
    val recalc = max(0.0, list * (1 - i.commission) - (paid - actualCommission))
    val sold = i.ordersPerDay * b * 30
    val batch = kotlin.math.ceil(i.ordersPerDay * b * i.stockDays).toInt()
    val taxBase = if (i.taxBase == TaxBase.CUSTOMER_PAID) paid else list
    return CalcResult(
        listPrice = list,
        price = list,
        paid = paid,
        recalc = recalc,
        commission = -i.commission * list,
        logistics = -i.logistics,
        nonBuyout = -(1 - b) / b * (i.logistics + i.returnLogistics),
        ads = -i.drr * list / b,
        acquiring = -i.acquiring * paid,
        storage = -i.storage,
        tax = -i.taxPct * taxBase,
        manager = -i.manager * list,
        cogs = -i.cogs,
        breakEvenPrice = null,
        maxDrr = 0.0,
        soldPerMonth = sold,
        firstBatch = batch * i.cogs,
        firstBatchUnits = batch,
    )
}

/**
 * Цифры для калькулятора из реальных продаж: всего магазина или одного товара за последние 30 дней.
 * Себестоимость берётся из введённой, если она есть.
 */
fun calcFromSales(l: SkuReport, cost: UnitCost?, settings: EconSettings, base: CalcInput = CalcInput()): CalcInput {
    val b = l.b
    val rev = b.revenue
    val n = l.netQty.coerceAtLeast(1)
    val notBought = (l.cancelledQty + l.returnQty).coerceAtLeast(1)
    return base.copy(
        price = if (l.netQty > 0) l.avgPrice else base.price,
        purchase = cost?.purchase ?: base.purchase,
        marking = cost?.marking ?: base.marking,
        packaging = cost?.packaging ?: base.packaging,
        inbound = cost?.otherTotal ?: base.inbound,
        commission = if (rev > 0) -b.commission / rev else base.commission,
        logistics = if (l.netQty > 0) -b.logistics / n else base.logistics,
        returnLogistics = if (b.returnLogistics < 0) -b.returnLogistics / notBought else base.returnLogistics,
        buyout = l.buyout ?: base.buyout,
        drr = if (l.drr > 0) l.drr else base.drr,
        acquiring = if (rev > 0) -b.acquiring / rev else base.acquiring,
        storage = if (l.netQty > 0) -b.storage / n else base.storage,
        // По фактическим продажам комиссия уже за вычетом скидки, поэтому скидку отдельно не задаём.
        ozonDiscount = 0.0,
        ozonPoints = 0.0,
        taxPct = settings.taxPct / 100,
        taxBase = settings.taxBase,
        manager = settings.managerPct / 100,
        stockDays = settings.stockTargetDays,
    )
}

/** Категория из аналитики Ozon «Что продавать → Категории». */
data class CategoryStat(
    val id: String,
    val name: String,
    /** Сумма заказов за период, ₽. */
    val gmv: Double,
    /** Рост суммы заказов к прошлому периоду, доля. */
    val gmvGrowth: Double,
    val items: Double,
    /** Средняя цена, ₽. */
    val avgPrice: Double,
    val buyout: Double,
    val sellers: Double,
    /** Доля топ-5 продавцов. */
    val leaderShare: Double,
)

/** Ответ /v1/analytics/category/comparison. Доли Ozon может отдавать и в процентах — приводим к долям. */
fun parseCategories(text: String): Pair<List<CategoryStat>, Boolean> {
    val root = parseJson(text)
    fun share(v: Double) = if (v > 1.0) v / 100 else v
    val list = root.arr("items").mapNotNull { i ->
        val name = i.str("label")
        if (name.isEmpty()) null else CategoryStat(
            id = i.str("id"), name = name,
            gmv = i.num("metric_gmv"), gmvGrowth = share(i.num("metric_gmv_growth")),
            items = i.num("metric_items"), avgPrice = i.num("metric_aiv"),
            buyout = share(i.num("metric_buyout")), sellers = i.num("metric_sellers"),
            leaderShare = share(i.num("metric_leader_share")),
        )
    }
    val hasNext = ((root as? kotlinx.serialization.json.JsonObject)?.get("has_next") as? kotlinx.serialization.json.JsonPrimitive)?.content == "true"
    return list to hasNext
}
