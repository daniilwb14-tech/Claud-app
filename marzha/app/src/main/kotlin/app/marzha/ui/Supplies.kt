package app.marzha.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.marzha.AppViewModel
import app.marzha.core.Supply
import app.marzha.core.SupplyStage
import app.marzha.core.supplyStateTitle

@Composable
private fun stageColor(s: SupplyStage): Color = when (s) {
    SupplyStage.PLANNED -> MaterialTheme.colorScheme.outline
    SupplyStage.ON_THE_WAY -> LocalPalette.current.bars
    SupplyStage.ARRIVED -> profitColor
    SupplyStage.PROBLEM -> lossColor
    SupplyStage.CANCELLED -> MaterialTheme.colorScheme.outline
}

/** Дата и время из ISO в «08.12, 12:00» по Москве; только дата — «08.12». */
private fun when_(iso: String): String {
    if (iso.length < 10) return ""
    val d = dayMonth(iso.take(10))
    if (iso.length < 16) return d
    return try {
        val t = java.time.OffsetDateTime.parse(iso).atZoneSameInstant(app.marzha.core.MOSCOW)
        "%02d.%02d, %02d:%02d".format(t.dayOfMonth, t.monthValue, t.hour, t.minute)
    } catch (e: Exception) {
        d
    }
}

/** Карточка на вкладке «Остатки»: сколько едет и сколько создано, но не отгружено. */
@Composable
fun SuppliesCard(vm: AppViewModel, open: () -> Unit) {
    val list = vm.supplies
    val going = list.filter { it.stage == SupplyStage.ON_THE_WAY }
    val planned = list.filter { it.stage == SupplyStage.PLANNED }
    val problems = list.filter { it.stage == SupplyStage.PROBLEM }
    Panel(onClick = open) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("Поставки", fontWeight = FontWeight.SemiBold)
                Hint(
                    if (list.isEmpty()) "Нет активных поставок или они ещё не загружены."
                    else buildList {
                        add("едет ${qty(going.sumOf { it.units })} шт в ${going.size} пост.")
                        if (planned.isNotEmpty()) add("не отгружено ${planned.size}")
                        if (problems.isNotEmpty()) add("с проблемами ${problems.size}")
                    }.joinToString(" · ")
                )
            }
            Text("›", color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.Bold, style = MaterialTheme.typography.titleLarge)
        }
    }
}

private enum class SupplyTab(val title: String, val stage: SupplyStage?) {
    ON_THE_WAY("Едут", SupplyStage.ON_THE_WAY), PLANNED("Не отгружены", SupplyStage.PLANNED),
    PROBLEM("Проблемы", SupplyStage.PROBLEM), ARRIVED("Приняты", SupplyStage.ARRIVED),
}

/** Отслеживание поставок: что едет, что создано, но не отгружено, что принято и где проблемы. */
@Composable
fun SuppliesScreen(vm: AppViewModel, back: () -> Unit, openProduct: (Long) -> Unit) {
    var tab by rememberSaveable { mutableStateOf(SupplyTab.ON_THE_WAY) }
    val all = vm.supplies
    val list = all.filter { it.stage == tab.stage }.sortedWith(
        if (tab == SupplyTab.ARRIVED) compareByDescending<Supply> { it.updated } else compareBy { it.timeslot.ifEmpty { "9999" } }
    )
    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().padding(4.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = back) { Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Назад") }
            Text("Поставки", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
        }
        LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 24.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            item {
                val going = all.filter { it.stage == SupplyStage.ON_THE_WAY }
                val planned = all.filter { it.stage == SupplyStage.PLANNED }
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Kpi("Едет на склады", "${qty(going.sumOf { it.units })} шт", "${going.size} поставок — учтено в остатках", Modifier.weight(1f))
                    Kpi("Создано, не отгружено", "${qty(planned.sumOf { it.units })} шт", "${planned.size} поставок — в остатках не учтено", Modifier.weight(1f))
                }
            }
            item {
                Hint(
                    "«Едет» — поставки, которые уже приняли на точке отгрузки, везут или принимают на складе. Только они считаются в остатках как «в пути». " +
                        "Созданные, но не отгруженные заявки в остатки не попадают. Принятые показаны за последние 3 недели.",
                    Modifier.padding(horizontal = 4.dp),
                )
            }
            item {
                ChoiceChips(SupplyTab.entries.map { t -> t to "${t.title} (${all.count { it.stage == t.stage }})" }, tab, { tab = it })
            }
            if (list.isEmpty()) item { Hint(if (all.isEmpty() && !vm.demo) "Поставок нет или они ещё не загружены — нажмите «Обновить» на главной." else "Здесь пусто.", Modifier.padding(16.dp)) }
            items(list, key = { it.supplyId }) { s -> SupplyCardView(s, openProduct) }
        }
    }
}

@Composable
private fun SupplyCardView(s: Supply, openProduct: (Long) -> Unit) {
    var open by rememberSaveable(s.supplyId) { mutableStateOf(false) }
    val color = stageColor(s.stage)
    Surface(shape = RoundedCornerShape(20.dp), color = MaterialTheme.colorScheme.surface, modifier = Modifier.fillMaxWidth()) {
        Column {
            Row(Modifier.fillMaxWidth().clickable { open = !open }.padding(16.dp), verticalAlignment = Alignment.Top) {
                Box(Modifier.padding(top = 5.dp).size(10.dp).clip(RoundedCornerShape(3.dp)).background(color))
                Spacer(Modifier.width(10.dp))
                Column(Modifier.weight(1f)) {
                    Text(s.warehouse.ifEmpty { "Склад не указан" }, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(supplyStateTitle(s.state), style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold, color = color)
                    Hint(
                        buildList {
                            add("№ ${s.orderNumber}")
                            when (s.stage) {
                                SupplyStage.ARRIVED -> if (s.updated.isNotEmpty()) add("принята ${when_(s.updated)}")
                                else -> if (s.timeslot.isNotEmpty()) add("слот ${when_(s.timeslot)}")
                            }
                            if (s.crossdock) add("кросс-докинг")
                        }.joinToString(" · ")
                    )
                    if (s.dropoff.isNotEmpty() && s.dropoff != s.warehouse) Hint("отгрузка: ${s.dropoff}")
                }
                Column(horizontalAlignment = Alignment.End) {
                    Text("${qty(s.units)} шт", fontWeight = FontWeight.SemiBold)
                    Hint("${s.items.size} тов. · ${if (open) "свернуть" else "состав"}")
                }
            }
            if (open) Column(Modifier.padding(start = 16.dp, end = 16.dp, bottom = 12.dp)) {
                if (s.items.isEmpty()) Hint("Состав поставки Ozon не отдал.")
                s.items.sortedByDescending { it.qty }.forEach { i ->
                    Row(
                        Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)).clickable { openProduct(i.sku) }.padding(vertical = 5.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(i.offerId.ifEmpty { i.name.ifEmpty { "SKU ${i.sku}" } }, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text("${qty(i.qty)} шт", fontWeight = FontWeight.Medium)
                    }
                }
            }
        }
    }
}
