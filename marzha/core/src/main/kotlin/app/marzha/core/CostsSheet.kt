package app.marzha.core

/**
 * Таблица себестоимости и настроек для переноса между устройствами и массовой загрузки.
 *
 * Лист «Себестоимость»: Артикул | SKU | Название | Закупка | КИЗ | Упаковка | Прочее | Свои статьи.
 * Свои статьи — текстом «Бирка = 3,5; Фулфилмент = 20». Листы «Расходы» и «Настройки» — по желанию.
 */
object CostsSheet {
    const val COSTS = "Себестоимость"
    const val EXPENSES = "Расходы"
    const val SETTINGS = "Настройки"
    val header = listOf("Артикул", "SKU", "Название", "Закупка, ₽", "КИЗ, ₽", "Упаковка, ₽", "Прочее, ₽", "Свои статьи (название = сумма; …)")

    fun extrasText(list: List<ExtraCost>) = list.joinToString("; ") { "${it.name} = ${fmt(it.amount)}" }

    private fun fmt(v: Double) = if (v == Math.floor(v)) v.toLong().toString() else v.toString().replace('.', ',')

    fun parseExtras(text: String): List<ExtraCost> = text.split(';', '\n').mapNotNull { part ->
        val i = part.lastIndexOf('=')
        if (i <= 0) null else num(part.substring(i + 1))?.let { ExtraCost(part.substring(0, i).trim(), it) }
    }.filter { it.name.isNotEmpty() && it.amount > 0 }

    /** Число из ячейки: «172,5», «172.5 ₽», «1 200». Пусто или не число — null. */
    fun num(s: String): Double? = s.replace(" ", "").replace(" ", "").replace("₽", "").replace("р.", "").replace(',', '.').trim()
        .takeIf { it.isNotEmpty() }?.toDoubleOrNull()

    /** Книга Excel: себестоимость по всем товарам (пустая — если не введена), расходы и настройки. */
    fun build(products: List<Product>, costs: Map<Long, UnitCost>, expenses: List<Expense>, settings: EconSettings): ByteArray {
        val rows = ArrayList<List<Any?>>()
        rows += header
        val skus = (products.map { it.sku } + costs.keys).distinct()
        val bySku = products.associateBy { it.sku }
        for (sku in skus.sortedBy { (bySku[it]?.offerId ?: "").lowercase() }) {
            val p = bySku[sku] ?: Product(sku)
            val c = costs[sku]
            rows += listOf(
                p.offerId, sku.toString(), p.name,
                c?.purchase?.takeIf { it > 0 }, c?.marking?.takeIf { it > 0 }, c?.packaging?.takeIf { it > 0 },
                c?.other?.takeIf { it > 0 }, c?.extras?.takeIf { it.isNotEmpty() }?.let(::extrasText),
            )
        }
        val exp = ArrayList<List<Any?>>()
        exp += listOf("Название", "Сумма, ₽", "Как часто (месяц / неделя / разово)", "Дата для разового (ГГГГ-ММ-ДД)")
        for (e in expenses) exp += listOf(
            e.name, e.amount,
            when (e.kind) { ExpenseKind.MONTHLY -> "месяц"; ExpenseKind.WEEKLY -> "неделя"; ExpenseKind.ONCE -> "разово" },
            e.date.ifEmpty { null },
        )
        val set = listOf(
            listOf("Параметр", "Значение"),
            listOf("Налог, %", settings.taxPct),
            listOf("Налог считается", if (settings.taxBase == TaxBase.CUSTOMER_PAID) "с оплаты клиента" else "со всех выкупов"),
            listOf("Менеджер, %", settings.managerPct),
            listOf("Запас товара, дней", settings.stockTargetDays),
        )
        return Xlsx.write(
            listOf(
                Xlsx.Sheet(COSTS, rows, listOf(22, 14, 40, 12, 10, 12, 12, 40)),
                Xlsx.Sheet(EXPENSES, exp, listOf(30, 14, 30, 26)),
                Xlsx.Sheet(SETTINGS, set, listOf(24, 22)),
            )
        )
    }

    class Imported(
        /** Себестоимость по SKU — только строки, где указана хоть одна сумма. */
        val costs: Map<Long, UnitCost>,
        /** Строки, которые не удалось сопоставить с товаром: артикул или SKU. */
        val unknown: List<String>,
        val expenses: List<Expense>?,
        val settings: EconSettings?,
    )

    /**
     * Разбирает загруженный файл: xlsx или CSV. Товар ищется по SKU, если его нет — по артикулу.
     * Столбцы находятся по заголовкам, поэтому порядок может быть любым.
     */
    fun parse(bytes: ByteArray, products: List<Product>, current: EconSettings): Imported {
        val sheets: Map<String, List<List<String>>> = if (Xlsx.isXlsx(bytes)) Xlsx.read(bytes) else mapOf(COSTS to csv(bytes))
        val costRows = sheets[COSTS] ?: sheets.values.firstOrNull { rows -> rows.firstOrNull()?.any { it.contains("Закупка", true) } == true } ?: emptyList()
        val bySku = products.associateBy { it.sku }
        val byOffer = products.associateBy { it.offerId.trim().lowercase() }
        val costs = LinkedHashMap<Long, UnitCost>()
        val unknown = ArrayList<String>()
        if (costRows.isNotEmpty()) {
            val h = costRows.first().map { it.lowercase() }
            fun idx(vararg keys: String) = h.indexOfFirst { cell -> keys.any { cell.contains(it) } }
            val iOffer = idx("артикул")
            val iSku = idx("sku")
            val iPurchase = idx("закупк", "себестоим")
            val iMark = idx("киз", "маркиров")
            val iPack = idx("упаков")
            val iOther = idx("прочее", "доставк")
            val iExtras = idx("свои стать")
            for (row in costRows.drop(1)) {
                fun cell(i: Int) = if (i >= 0) row.getOrNull(i).orEmpty().trim() else ""
                val skuText = cell(iSku)
                val offer = cell(iOffer)
                if (skuText.isEmpty() && offer.isEmpty()) continue
                val sku = num(skuText)?.toLong()?.takeIf { it in bySku } ?: byOffer[offer.lowercase()]?.sku ?: num(skuText)?.toLong()
                val c = UnitCost(
                    num(cell(iPurchase)) ?: 0.0, num(cell(iMark)) ?: 0.0, num(cell(iPack)) ?: 0.0, num(cell(iOther)) ?: 0.0,
                    parseExtras(cell(iExtras)),
                )
                if (c.total <= 0) continue
                if (sku == null || (sku !in bySku && products.isNotEmpty())) {
                    unknown += offer.ifEmpty { skuText }
                    if (sku == null) continue
                }
                costs[sku] = c
            }
        }
        val expenses = sheets[EXPENSES]?.drop(1)?.mapNotNull { r ->
            val name = r.getOrNull(0).orEmpty().trim()
            val amount = num(r.getOrNull(1).orEmpty()) ?: return@mapNotNull null
            if (name.isEmpty() || amount <= 0) return@mapNotNull null
            val kindText = r.getOrNull(2).orEmpty().lowercase()
            val kind = when {
                kindText.contains("недел") -> ExpenseKind.WEEKLY
                kindText.contains("раз") -> ExpenseKind.ONCE
                else -> ExpenseKind.MONTHLY
            }
            Expense(0, name, amount, kind, if (kind == ExpenseKind.ONCE) r.getOrNull(3).orEmpty().trim().take(10) else "")
        }
        val settings = sheets[SETTINGS]?.let { rows ->
            val m = rows.drop(1).associate { it.getOrNull(0).orEmpty().lowercase() to it.getOrNull(1).orEmpty() }
            fun find(key: String) = m.entries.firstOrNull { it.key.contains(key) }?.value
            current.copy(
                taxPct = find("налог,")?.let(::num) ?: current.taxPct,
                taxBase = find("налог счита")?.let { if (it.contains("клиент", true)) TaxBase.CUSTOMER_PAID else TaxBase.ALL } ?: current.taxBase,
                managerPct = find("менеджер")?.let(::num) ?: current.managerPct,
                stockTargetDays = find("запас")?.let(::num)?.toInt()?.coerceIn(1, 365) ?: current.stockTargetDays,
            )
        }
        return Imported(costs, unknown, expenses, settings)
    }

    /** CSV с разделителем «;», «,» или табуляцией; кавычки поддерживаются. */
    fun csv(bytes: ByteArray): List<List<String>> {
        val text = bytes.toString(Charsets.UTF_8).removePrefix("﻿")
        val first = text.lineSequence().firstOrNull().orEmpty()
        val sep = listOf(';', '\t', ',').maxByOrNull { c -> first.count { it == c } } ?: ';'
        val rows = ArrayList<List<String>>()
        var cur = ArrayList<String>()
        val sb = StringBuilder()
        var quoted = false
        var i = 0
        while (i < text.length) {
            val ch = text[i]
            when {
                quoted && ch == '"' && i + 1 < text.length && text[i + 1] == '"' -> { sb.append('"'); i++ }
                ch == '"' -> quoted = !quoted
                !quoted && ch == sep -> { cur += sb.toString(); sb.clear() }
                !quoted && (ch == '\n' || ch == '\r') -> {
                    if (ch == '\r' && i + 1 < text.length && text[i + 1] == '\n') i++
                    cur += sb.toString(); sb.clear()
                    if (cur.any { it.isNotBlank() }) rows += cur
                    cur = ArrayList()
                }
                else -> sb.append(ch)
            }
            i++
        }
        cur += sb.toString()
        if (cur.any { it.isNotBlank() }) rows += cur
        return rows
    }
}
