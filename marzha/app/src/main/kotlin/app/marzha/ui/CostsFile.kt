package app.marzha.ui

import android.content.Context
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import app.marzha.AppViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val XLSX = "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"

/**
 * Кнопки «Скачать таблицу» и «Загрузить таблицу» с объяснением.
 * Одна и та же книга Excel служит шаблоном для заполнения себестоимости и переносом на другое устройство.
 */
@Composable
fun CostsFilePanel(vm: AppViewModel, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var status by remember { mutableStateOf<String?>(null) }
    var result by remember { mutableStateOf<AppViewModel.ImportResult?>(null) }
    var busy by remember { mutableStateOf(false) }

    val save = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument(XLSX)) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            busy = true
            status = try {
                val bytes = vm.exportCosts()
                withContext(Dispatchers.IO) { write(context, uri, bytes) }
                "Таблица сохранена. Заполните или перенесите её на другое устройство и загрузите там кнопкой «Загрузить таблицу»."
            } catch (e: Exception) {
                "Не удалось сохранить: ${e.message ?: e}"
            }
            busy = false
        }
    }
    val load = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            busy = true
            val bytes = withContext(Dispatchers.IO) { runCatching { context.contentResolver.openInputStream(uri)?.use { it.readBytes() } }.getOrNull() }
            result = if (bytes == null) AppViewModel.ImportResult(0, emptyList(), 0, false, "Не удалось открыть файл.") else vm.importCosts(bytes)
            status = null
            busy = false
        }
    }

    Panel(modifier) {
        Text("Себестоимость таблицей", fontWeight = FontWeight.SemiBold)
        Hint(
            "Скачайте таблицу Excel со всеми товарами, впишите закупку, КИЗ, упаковку и загрузите обратно — себестоимость подтянется ко всем товарам сразу. " +
                "Эта же таблица переносит себестоимость, свои расходы и налоговые настройки на другой телефон или планшет."
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(top = 8.dp)) {
            Button(onClick = { save.launch("marzha_sebestoimost_${vm.profile.name.replace(Regex("[^A-Za-zА-Яа-я0-9]+"), "_")}.xlsx") }, enabled = !busy, modifier = Modifier.weight(1f)) {
                Text("Скачать таблицу")
            }
            OutlinedButton(
                onClick = { load.launch(arrayOf(XLSX, "text/csv", "text/comma-separated-values", "text/plain", "application/vnd.ms-excel", "application/octet-stream")) },
                enabled = !busy, modifier = Modifier.weight(1f),
            ) { Text("Загрузить таблицу") }
        }
        if (busy) LinearProgressIndicator(Modifier.fillMaxWidth().padding(top = 8.dp))
        status?.let { Hint(it, Modifier.padding(top = 6.dp)) }
    }

    result?.let { r ->
        AlertDialog(
            onDismissRequest = { result = null },
            title = { Text(if (r.error != null) "Не получилось" else "Таблица загружена") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    if (r.error != null) Text(r.error) else {
                        Text("Себестоимость обновлена у ${r.costs} тов.")
                        if (r.expenses > 0) Text("Свои расходы: ${r.expenses} — совпавшие по названию обновлены, новые добавлены.")
                        if (r.settings) Text("Налог, менеджер и запас товара — взяты из таблицы.")
                        if (r.unknown.isNotEmpty()) {
                            Text("Не нашли в кабинете ${r.unknown.size} строк(и):", fontWeight = FontWeight.Medium)
                            Hint(r.unknown.take(15).joinToString(", ") + if (r.unknown.size > 15) " …" else "")
                            Hint("Проверьте артикул или SKU. Если товар появится в кабинете позже — загрузите таблицу ещё раз.")
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { result = null }) { Text("Понятно") } },
        )
    }
}

private fun write(context: Context, uri: Uri, bytes: ByteArray) {
    context.contentResolver.openOutputStream(uri, "wt")?.use { it.write(bytes) } ?: error("нет доступа к файлу")
}
