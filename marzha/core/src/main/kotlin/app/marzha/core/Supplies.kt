package app.marzha.core

/** Этап поставки FBO: что из этого реально считать товаром «в пути». */
enum class SupplyStage(val title: String) {
    /** Заявку создали, но товар ещё не отгрузили — в остатках не учитывается. */
    PLANNED("Создана, не отгружена"),

    /** Отгружена: принята на точке отгрузки, в пути или на приёмке — учитывается как «едет». */
    ON_THE_WAY("Едет на склад"),

    /** Принята складом — товар уже в остатках склада. */
    ARRIVED("Принята"),

    /** Отказ в приёмке, спор по актам, просрочка. */
    PROBLEM("Проблема"),
    CANCELLED("Отменена"),
}

/** Статус Ozon → этап и человеческое название. */
fun supplyStage(state: String): SupplyStage = when (state) {
    "DATA_FILLING", "READY_TO_SUPPLY" -> SupplyStage.PLANNED
    "ACCEPTED_AT_SUPPLY_WAREHOUSE", "IN_TRANSIT", "ACCEPTANCE_AT_STORAGE_WAREHOUSE" -> SupplyStage.ON_THE_WAY
    "REPORTS_CONFIRMATION_AWAITING", "COMPLETED" -> SupplyStage.ARRIVED
    "CANCELLED" -> SupplyStage.CANCELLED
    else -> SupplyStage.PROBLEM
}

fun supplyStateTitle(state: String): String = when (state) {
    "DATA_FILLING" -> "Заполнение данных"
    "READY_TO_SUPPLY" -> "Готова к отгрузке"
    "ACCEPTED_AT_SUPPLY_WAREHOUSE" -> "Принята на точке отгрузки"
    "IN_TRANSIT" -> "В пути"
    "ACCEPTANCE_AT_STORAGE_WAREHOUSE" -> "Приёмка на складе"
    "REPORTS_CONFIRMATION_AWAITING" -> "Согласование актов"
    "REPORT_REJECTED" -> "Спор по актам"
    "COMPLETED" -> "Завершена"
    "REJECTED_AT_SUPPLY_WAREHOUSE" -> "Отказано в приёмке"
    "CANCELLED" -> "Отменена"
    "OVERDUE" -> "Просрочена"
    else -> state
}

data class SupplyItem(val sku: Long, val offerId: String, val name: String, val qty: Int)

/** Одна поставка на склад Ozon (в заявке их может быть несколько — по складам и кластерам). */
data class Supply(
    val supplyId: Long,
    val orderId: Long,
    val orderNumber: String,
    val state: String,
    val created: String,
    val updated: String,
    /** Начало тайм-слота — когда везти или привезли. */
    val timeslot: String,
    val dropoff: String,
    val warehouse: String,
    val clusterId: Long,
    val arrival: String,
    val bundleId: String,
    val crossdock: Boolean,
    val items: List<SupplyItem> = emptyList(),
) {
    val stage: SupplyStage get() = supplyStage(state)
    val units: Int get() = items.sumOf { it.qty }
}

/** Ответ /v3/supply-order/list. */
fun parseSupplyIds(text: String): Pair<List<Long>, String> {
    val root = parseJson(text)
    val ids = root.arr("order_ids").mapNotNull { toNum(it).toLong().takeIf { id -> id != 0L } }
    return ids to root.str("last_id")
}

/** Ответ /v3/supply-order/get: поставки без товаров (товары — отдельным запросом по bundle_id). */
fun parseSupplyOrders(text: String): List<Supply> {
    val out = ArrayList<Supply>()
    for (o in parseJson(text).arr("orders")) {
        val orderId = o.long("order_id")
        val slot = o.obj("timeslot").obj("timeslot").str("from")
        val supplies = o.arr("supplies")
        for (s in supplies) {
            val wh = s.obj("storage_warehouse")
            out += Supply(
                supplyId = s.long("supply_id").takeIf { it != 0L } ?: orderId,
                orderId = orderId,
                orderNumber = o.str("order_number"),
                // У поставки свой статус; если его нет — статус заявки.
                state = s.str("state").takeIf { it.isNotEmpty() && it != "UNSPECIFIED" } ?: o.str("state"),
                created = o.str("created_date"),
                updated = o.str("state_updated_date"),
                timeslot = slot,
                dropoff = o.obj("dropoff_warehouse").str("name"),
                warehouse = wh.str("name"),
                clusterId = s.long("macrolocal_cluster_id"),
                arrival = wh.str("arrival_date"),
                bundleId = s.str("bundle_id"),
                crossdock = s.str("is_crossdock") == "true",
            )
        }
    }
    return out
}

/** Ответ /v1/supply-order/bundle: товары, last_id и есть ли ещё. */
fun parseSupplyBundle(text: String): Triple<List<SupplyItem>, String, Boolean> {
    val root = parseJson(text)
    val items = root.arr("items").mapNotNull { i ->
        val sku = i.long("sku")
        if (sku == 0L) null else SupplyItem(sku, i.str("offer_id"), i.str("name"), i.int("quantity"))
    }
    return Triple(items, root.str("last_id"), root.str("has_next") == "true")
}

/** Сколько каждого товара реально едет на склады: только отгруженные поставки. */
fun inTransitBySku(supplies: List<Supply>): Map<Long, Int> =
    supplies.filter { it.stage == SupplyStage.ON_THE_WAY }
        .flatMap { it.items }
        .groupBy { it.sku }
        .mapValues { (_, l) -> l.sumOf { it.qty } }

/** То же по кластерам размещения: ключ — товар и кластер. */
fun inTransitBySkuCluster(supplies: List<Supply>): Map<Pair<Long, Long>, Int> {
    val out = HashMap<Pair<Long, Long>, Int>()
    for (s in supplies) if (s.stage == SupplyStage.ON_THE_WAY) for (i in s.items) {
        val k = i.sku to s.clusterId
        out[k] = (out[k] ?: 0) + i.qty
    }
    return out
}
