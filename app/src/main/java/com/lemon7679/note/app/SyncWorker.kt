package com.lemon7679.note.app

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
import androidx.work.workDataOf
import com.lemon7679.note.NoteApplication
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.concurrent.TimeUnit

/**
 * Sync while the app is not on screen. Android cuts the network of background apps, but a
 * WorkManager job with a network constraint keeps it for as long as the job runs.
 *
 *  - periodic: every 15 minutes (the shortest Android allows) while a network is there;
 *    follows the change feed and, when it is due, lists the whole NAS folder.
 *  - soon: once, right after the app goes to the background, to upload pending edits.
 */
class SyncWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val model = (applicationContext as? NoteApplication)?.model ?: return Result.success()
        val catchUp = inputData.getBoolean(KEY_CATCH_UP, false)
        // AppModel is main-thread only; the sync itself runs on Dispatchers.IO inside the engine.
        val ok = withContext(Dispatchers.Main) { model.syncAllAndWait(catchUp) }
        return if (ok || catchUp || runAttemptCount >= 2) Result.success() else Result.retry()
    }

    companion object {
        private const val KEY_CATCH_UP = "catchUp"
        private const val PERIODIC = "note-sync-periodic"
        private const val SOON = "note-sync-soon"
        private val online = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()

        /** Keeps the periodic background sync scheduled (survives restarts of the device). */
        fun schedulePeriodic(context: Context) {
            val request = PeriodicWorkRequestBuilder<SyncWorker>(15, TimeUnit.MINUTES)
                .setConstraints(online)
                .setInputData(workDataOf(KEY_CATCH_UP to true))
                .build()
            WorkManager.getInstance(context)
                .enqueueUniquePeriodicWork(PERIODIC, ExistingPeriodicWorkPolicy.KEEP, request)
        }

        /** Uploads what is pending as soon as a network is there. */
        fun syncSoon(context: Context) {
            val request = OneTimeWorkRequestBuilder<SyncWorker>()
                .setConstraints(online)
                .setInputData(workDataOf(KEY_CATCH_UP to false))
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork(SOON, ExistingWorkPolicy.REPLACE, request)
        }
    }
}
