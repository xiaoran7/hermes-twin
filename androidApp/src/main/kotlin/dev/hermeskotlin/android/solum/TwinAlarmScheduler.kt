package dev.hermeskotlin.android.solum

import android.annotation.SuppressLint
import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import dev.hermeskotlin.core.schedule.ScheduleAlarmSync
import dev.hermeskotlin.core.schedule.ScheduleEvent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.concurrent.atomic.AtomicReference

/**
 * Faithful Android port of Solum's `AlarmScheduler` implementing [ScheduleAlarmSync].
 *
 * All alarm state lives in `alarm-schedule.json` under `dataDir`, fired reminders are tracked in
 * `alarm-fired.json` (pruned past 48h) so a fired lead-time reminder is never re-armed at
 * `startEpochMs`, and the OS [AlarmManager] registry is treated as a disposable mirror capped at
 * [MAX_ARMED_ALARMS]. Disk I/O and Binder calls execute off the Main Thread on [Dispatchers.IO].
 */
class TwinAlarmScheduler(
    context: Context,
) : ScheduleAlarmSync {

    private val appContext: Context = context.applicationContext
    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val pendingEvents = AtomicReference<List<ScheduleEvent>?>(null)

    override fun syncAlarms(events: List<ScheduleEvent>) {
        pendingEvents.set(events.toList())
        ioScope.launch {
            drainPendingSync()
        }
    }

    private fun drainPendingSync() {
        synchronized(alarmLock) {
            while (true) {
                val latest = pendingEvents.getAndSet(null) ?: return
                syncAlarmsLocked(appContext, latest)
            }
        }
    }

    data class Item(
        val id: Long,
        val atMs: Long,
        val title: String,
        val body: String,
        val eventStartMs: Long = 0L,
    )

    private data class FiredRecord(
        val id: Long,
        val eventStartMs: Long,
        val firedAtMs: Long,
    )

    companion object {
        private const val TAG = "TwinAlarmScheduler"
        private const val FILE = "alarm-schedule.json"
        private const val FIRED_FILE = "alarm-fired.json"
        private const val FIRED_RETENTION_MS = 48L * 60L * 60L * 1000L
        const val MAX_ARMED_ALARMS = 450

        const val ACTION_FIRE = "dev.hermeskotlin.android.solum.ALARM_FIRE"
        const val EXTRA_ID = "id"
        const val EXTRA_TITLE = "title"
        const val EXTRA_BODY = "body"
        const val EXTRA_EVENT_START_MS = "event_start_ms"

        private val alarmLock = Any()

        private fun scheduleFile(ctx: Context): File = File(ctx.dataDir, FILE)
        private fun firedFile(ctx: Context): File = File(ctx.dataDir, FIRED_FILE)

        private fun syncAlarmsLocked(ctx: Context, events: List<ScheduleEvent>) {
            val now = System.currentTimeMillis()
            val fired = loadFiredLocked(ctx, now)
            val items = events
                .asSequence()
                .filter { !it.cancelled }
                .mapNotNull { event ->
                    val alarmId = stableAlarmId(event.id)
                    val alreadyFired = fired.any { rec ->
                        rec.id == alarmId && (rec.eventStartMs == 0L || rec.eventStartMs == event.startEpochMs)
                    }
                    if (alreadyFired) return@mapNotNull null

                    val leadMs = event.leadMinutes.coerceAtLeast(0) * 60_000L
                    val preferredFire = event.startEpochMs - leadMs
                    val fireAt = when {
                        preferredFire > now -> preferredFire
                        event.startEpochMs > now -> event.startEpochMs
                        else -> return@mapNotNull null
                    }
                    val body = buildString {
                        if (event.leadMinutes > 0 && fireAt == preferredFire) {
                            append("提前 ${event.leadMinutes} 分钟提醒")
                        } else {
                            append("日程即将开始")
                        }
                        if (event.notes.isNotBlank()) {
                            append(" · ")
                            append(event.notes.replace('\n', ' ').take(120))
                        }
                    }
                    Item(
                        id = alarmId,
                        atMs = fireAt,
                        title = event.title.ifBlank { "日程提醒" },
                        body = body,
                        eventStartMs = event.startEpochMs,
                    )
                }
                .sortedBy { it.atMs }
                .take(MAX_ARMED_ALARMS)
                .toList()

            try {
                replaceAll(ctx, items)
            } catch (e: IOException) {
                Log.e(TAG, "Failed to persist alarm-schedule.json; existing alarms left intact", e)
            }
        }

        fun load(ctx: Context): List<Item> = synchronized(alarmLock) {
            val file = scheduleFile(ctx)
            if (!file.exists()) return@synchronized emptyList()
            try {
                val arr = JSONArray(file.readText(Charsets.UTF_8))
                (0 until arr.length()).map { idx ->
                    val obj = arr.getJSONObject(idx)
                    Item(
                        id = obj.getLong("id"),
                        atMs = obj.getLong("atMs"),
                        title = obj.getString("title"),
                        body = obj.optString("body"),
                        eventStartMs = obj.optLong("eventStartMs", 0L),
                    )
                }
            } catch (e: Exception) {
                Log.w(TAG, "Failed to read $FILE; returning empty alarm set", e)
                emptyList()
            }
        }

        private fun loadFiredLocked(ctx: Context, nowMs: Long): List<FiredRecord> {
            val file = firedFile(ctx)
            if (!file.exists()) return emptyList()
            val cutoff = nowMs - FIRED_RETENTION_MS
            val rawList = try {
                val arr = JSONArray(file.readText(Charsets.UTF_8))
                (0 until arr.length()).mapNotNull { idx ->
                    val obj = arr.optJSONObject(idx) ?: return@mapNotNull null
                    val firedAt = obj.optLong("firedAtMs", 0L)
                    if (firedAt < cutoff) return@mapNotNull null
                    FiredRecord(
                        id = obj.getLong("id"),
                        eventStartMs = obj.optLong("eventStartMs", 0L),
                        firedAtMs = firedAt,
                    )
                }
            } catch (e: Exception) {
                Log.w(TAG, "Failed to read $FIRED_FILE; starting fresh", e)
                emptyList()
            }
            return rawList
        }

        private fun saveFiredLocked(ctx: Context, records: List<FiredRecord>): Boolean {
            val arr = JSONArray()
            for (rec in records) {
                arr.put(
                    JSONObject()
                        .put("id", rec.id)
                        .put("eventStartMs", rec.eventStartMs)
                        .put("firedAtMs", rec.firedAtMs),
                )
            }
            return writeAtomically(ctx, FIRED_FILE, arr.toString())
        }

        /**
         * Atomically persists `alarm-schedule.json` (`tmp` -> `fd.sync()` -> rename) and returns
         * whether the commit succeeded. Never truncates the live file in place.
         */
        private fun saveLocked(ctx: Context, items: List<Item>): Boolean {
            val arr = JSONArray()
            for (item in items) {
                arr.put(
                    JSONObject()
                        .put("id", item.id)
                        .put("atMs", item.atMs)
                        .put("title", item.title)
                        .put("body", item.body)
                        .put("eventStartMs", item.eventStartMs),
                )
            }
            return writeAtomically(ctx, FILE, arr.toString())
        }

        private fun writeAtomically(ctx: Context, fileName: String, content: String): Boolean {
            val target = File(ctx.dataDir, fileName)
            val tmp = File(ctx.dataDir, "$fileName.tmp")
            return try {
                FileOutputStream(tmp).use { out ->
                    out.write(content.toByteArray(Charsets.UTF_8))
                    out.fd.sync()
                }
                if (!tmp.renameTo(target)) {
                    tmp.delete()
                    return false
                }
                true
            } catch (e: Exception) {
                Log.e(TAG, "Atomic write of $fileName failed", e)
                runCatching { tmp.delete() }
                false
            }
        }

        fun canExact(ctx: Context): Boolean {
            val am = ctx.getSystemService(Context.ALARM_SERVICE) as AlarmManager
            return Build.VERSION.SDK_INT < Build.VERSION_CODES.S || am.canScheduleExactAlarms()
        }

        /**
         * Persists [items] atomically FIRST, then cancels all previously armed alarms using
         * [PendingIntent.FLAG_NO_CREATE] + [PendingIntent.cancel], and arms [items].
         * Throws [IOException] if save fails so previously armed OS alarms stay untouched.
         */
        @Throws(IOException::class)
        fun replaceAll(ctx: Context, items: List<Item>): Boolean = synchronized(alarmLock) {
            val am = ctx.getSystemService(Context.ALARM_SERVICE) as AlarmManager
            val bounded = items.sortedBy { it.atMs }.take(MAX_ARMED_ALARMS)
            // Capture the outgoing alarm set BEFORE overwriting alarm-schedule.json.
            val previous = load(ctx)
            // Persist BEFORE cancelling old alarms: a disk error must leave existing alarms intact.
            if (!saveLocked(ctx, bounded)) {
                throw IOException("无法保存提醒计划（$FILE），未改动已挂载的闹钟")
            }
            for (old in previous) {
                val existing = pendingOrNull(ctx, old)
                if (existing != null) {
                    am.cancel(existing)
                    existing.cancel()
                }
            }
            applyAll(ctx, bounded)
        }

        /** Arms up to [MAX_ARMED_ALARMS] nearest future (and missed pre-start) items; used by [replaceAll] and [TwinBootReceiver]. */
        @SuppressLint("ScheduleExactAlarm") // Guarded explicitly via canExact() + SecurityException fallback.
        fun applyAll(ctx: Context, items: List<Item> = load(ctx)): Boolean = synchronized(alarmLock) {
            val am = ctx.getSystemService(Context.ALARM_SERVICE) as AlarmManager
            val now = System.currentTimeMillis()
            val exact = canExact(ctx)
            val fired = loadFiredLocked(ctx, now)
            val upcoming = items
                .mapNotNull { item ->
                    val alreadyFired = fired.any { rec ->
                        rec.id == item.id &&
                            (rec.eventStartMs == 0L || item.eventStartMs == 0L || rec.eventStartMs == item.eventStartMs)
                    }
                    if (alreadyFired) return@mapNotNull null
                    when {
                        item.atMs > now -> item
                        now < item.eventStartMs -> {
                            val catchUpAt = maxOf(now + 1_000L, minOf(now + 5_000L, item.eventStartMs))
                            item.copy(atMs = catchUpAt)
                        }
                        else -> null
                    }
                }
                .sortedBy { it.atMs }
                .take(MAX_ARMED_ALARMS)
            for (item in upcoming) {
                val pi = pending(ctx, item)
                try {
                    if (exact) {
                        am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, item.atMs, pi)
                    } else {
                        am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, item.atMs, pi)
                    }
                } catch (_: SecurityException) {
                    // Exact alarm access revoked mid-flight: degrade cleanly to inexact wake alarm.
                    try {
                        am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, item.atMs, pi)
                    } catch (e: IllegalStateException) {
                        Log.w(TAG, "AlarmManager concurrent limit reached while arming fallback ${item.id}", e)
                        break
                    }
                } catch (e: IllegalStateException) {
                    Log.w(TAG, "AlarmManager concurrent limit reached while arming ${item.id}", e)
                    break
                }
            }
            exact
        }

        /**
         * Records ([id], [eventStartMs]) in `alarm-fired.json` (pruned past 48h) and removes [id]
         * from `alarm-schedule.json` so neither a reboot nor a later `syncAlarms()` re-arms it.
         */
        fun markFiredAndRemove(ctx: Context, id: Long, eventStartMs: Long = 0L) = synchronized(alarmLock) {
            val now = System.currentTimeMillis()
            val prunedFired = loadFiredLocked(ctx, now)
                .filterNot { it.id == id && it.eventStartMs == eventStartMs }
            saveFiredLocked(ctx, prunedFired + FiredRecord(id = id, eventStartMs = eventStartMs, firedAtMs = now))
            saveLocked(ctx, load(ctx).filterNot { it.id == id })
        }

        /** Removes a fired one-shot reminder from `alarm-schedule.json` and marks it fired. */
        fun remove(ctx: Context, id: Long) {
            markFiredAndRemove(ctx, id, eventStartMs = 0L)
        }

        /** Stable non-negative 63-bit alarm id derived from [eventId] via FNV-1a. */
        fun stableAlarmId(eventId: String): Long {
            var hash = -3750763034362895579L
            for (ch in eventId) {
                hash = hash xor ch.code.toLong()
                hash *= 1099511628211L
            }
            return (hash and 0x7fff_ffff_ffff_ffffL).let { if (it == 0L) 1L else it }
        }

        private fun pending(ctx: Context, item: Item): PendingIntent {
            val intent = Intent(ctx, TwinAlarmReceiver::class.java)
                .setAction(ACTION_FIRE)
                .putExtra(EXTRA_ID, item.id)
                .putExtra(EXTRA_TITLE, item.title)
                .putExtra(EXTRA_BODY, item.body)
                .putExtra(EXTRA_EVENT_START_MS, item.eventStartMs)
            return PendingIntent.getBroadcast(
                ctx,
                (item.id and 0x7fff_ffffL).toInt(),
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        }

        private fun pendingOrNull(ctx: Context, item: Item): PendingIntent? {
            val intent = Intent(ctx, TwinAlarmReceiver::class.java)
                .setAction(ACTION_FIRE)
            return PendingIntent.getBroadcast(
                ctx,
                (item.id and 0x7fff_ffffL).toInt(),
                intent,
                PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE,
            )
        }
    }
}
