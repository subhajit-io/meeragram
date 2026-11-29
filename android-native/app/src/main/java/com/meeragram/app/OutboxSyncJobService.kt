package com.meeragram.app

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import java.util.concurrent.Executors

/**
 * Lightweight background JobService that flushes queued encrypted outbox frames
 * whenever network connectivity returns, without keeping a foreground service alive.
 */
class OutboxSyncJobService : JobService() {
    private val exec = Executors.newSingleThreadExecutor()

    override fun onStartJob(params: JobParameters?): Boolean {
        val p = params ?: return false
        exec.execute {
            val prefs = getSharedPreferences("meeragram_prefs", MODE_PRIVATE)
            val relayUrl = prefs.getString("relay_url", "http://10.0.2.2:3777") ?: "http://10.0.2.2:3777"
            val db = ChatDb(applicationContext)
            val roomIds = db.getAllOutboxRoomIds()
            if (roomIds.isEmpty()) {
                jobFinished(p, false)
                return@execute
            }

            val contactsByRoom = db.getContacts(includeBlocked = true).associateBy { it.roomId }
            var anyFailed = false
            for (roomId in roomIds) {
                val outbox = db.getOutbox(roomId)
                if (outbox.isEmpty()) continue
                val lastSeq = db.getMaxSeq(roomId)
                val wakeupTo = contactsByRoom[roomId]?.peerHandle ?: ""
                try {
                    val reqBytes = MicroPacket.encodeSyncRequest(roomId, lastSeq, outbox.map { it.frame })
                    val resBytes = RelayClient.postSync(relayUrl, reqBytes, wakeupTo)
                    MicroPacket.decodeSyncResponse(resBytes)
                    for (o in outbox) db.deleteOutbox(o.clientMsgId)
                } catch (_: Exception) {
                    anyFailed = true
                }
            }
            jobFinished(p, anyFailed)
        }
        return true
    }

    override fun onStopJob(params: JobParameters?): Boolean = true

    override fun onDestroy() {
        exec.shutdownNow()
        super.onDestroy()
    }

    companion object {
        private const val JOB_ID = 36901

        fun schedule(context: Context) {
            val js = context.getSystemService(Context.JOB_SCHEDULER_SERVICE) as? JobScheduler ?: return
            val info = JobInfo.Builder(JOB_ID, ComponentName(context, OutboxSyncJobService::class.java))
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                .setBackoffCriteria(15_000L, JobInfo.BACKOFF_POLICY_EXPONENTIAL)
                .build()
            js.schedule(info)
        }
    }
}
