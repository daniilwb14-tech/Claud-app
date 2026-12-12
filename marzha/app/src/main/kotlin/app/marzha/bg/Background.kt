package app.marzha.bg

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import app.marzha.core.MOSCOW
import app.marzha.data.Db
import app.marzha.data.Profiles
import app.marzha.data.Store
import app.marzha.data.Sync
import kotlinx.coroutines.sync.Mutex
import java.time.LocalDate
import java.util.concurrent.TimeUnit

/** Один замок на загрузку: фон и кнопка «Обновить» не тянут одно и то же одновременно. */
object SyncGate {
    val mutex = Mutex()
}

/** Фоновая загрузка всех подключённых кабинетов; после неё обновляется виджет. */
class SyncWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val ctx = applicationContext
        // Если прямо сейчас грузит приложение — фону делать нечего.
        if (!SyncGate.mutex.tryLock()) {
            MarzhaWidget.refreshAll(ctx)
            return Result.success()
        }
        var failed = false
        try {
            val today = LocalDate.now(MOSCOW)
            val profiles = Profiles(ctx)
            // Сначала текущий кабинет — его показывает виджет.
            val order = profiles.list().sortedBy { if (it.id == profiles.currentId) 0 else 1 }
            for (p in order) {
                val store = Store(ctx, p.prefsName)
                if (!store.hasKeys || store.demo) continue
                try {
                    val from = store.historyFrom ?: today.minusDays(35)
                    Sync(Db.get(ctx, p.dbName), store).run(from, today) {}
                } catch (e: Exception) {
                    failed = true
                }
                if (p.id == profiles.currentId) MarzhaWidget.refreshAll(ctx)
            }
        } finally {
            SyncGate.mutex.unlock()
            MarzhaWidget.refreshAll(ctx, updating = false)
        }
        return if (failed && runAttemptCount < 2) Result.retry() else Result.success()
    }
}

object Background {
    private const val PERIODIC = "marzha_periodic_sync"
    private const val NOW = "marzha_sync_now"

    private val network = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()

    /** Включает или выключает автообновление; [minutes] = 0 — выключено. Android не даёт чаще раза в 15 минут. */
    fun schedule(context: Context, minutes: Int) {
        val wm = WorkManager.getInstance(context)
        if (minutes <= 0) {
            wm.cancelUniqueWork(PERIODIC)
            return
        }
        val req = PeriodicWorkRequestBuilder<SyncWorker>(minutes.coerceAtLeast(15).toLong(), TimeUnit.MINUTES)
            .setConstraints(network)
            .build()
        wm.enqueueUniquePeriodicWork(PERIODIC, ExistingPeriodicWorkPolicy.UPDATE, req)
    }

    /** Обновить прямо сейчас (кнопка на виджете). */
    fun syncNow(context: Context) {
        val req = OneTimeWorkRequestBuilder<SyncWorker>().setConstraints(network).build()
        WorkManager.getInstance(context).enqueueUniqueWork(NOW, ExistingWorkPolicy.KEEP, req)
    }
}
