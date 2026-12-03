package com.hello.kitty.schedule

import android.content.Context
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject

/**
 * One persistent record per claimed slot: which phase it reached, when it was picked up and how
 * many attempts were made. Written synchronously (commit) right before every tap so that a
 * process death cannot erase the fact that a tap may already be on screen.
 *
 * Records are keyed by slot time: an overlapping shift must never overwrite the phase of the
 * shift that is still running, or a "tap may already be sent" state would be lost.
 */
internal object RunStateStore {
    private const val TAG = "RunStateStore"
    private const val PREF_NAME = "attendance_run_state"
    private const val KEY_RECORDS = "records"
    private const val MAX_RECORDS = 6

    /** How long after the slot a not-yet-clicked run may still be resumed. */
    const val RESUME_WINDOW_MS = 5 * 60_000L

    /** Hard cap on automatic attempts per slot. */
    const val MAX_ATTEMPTS_PER_SLOT = 2

    data class Snapshot(
        val phase: String,
        val slotAt: Long,
        val claimedAt: Long,
        val updatedAt: Long,
        val attempts: Int,
        val punch: String,
        val source: String,
        val note: String
    )

    /** Guards read-modify-write of the JSON array across Binder, receiver and worker threads. */
    private val lock = Any()

    private fun prefs(context: Context) = context.applicationContext
        .getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)

    private fun readAll(context: Context): MutableList<Snapshot> {
        val raw = prefs(context).getString(KEY_RECORDS, null) ?: return mutableListOf()
        val array = runCatching { JSONArray(raw) }.getOrNull() ?: return mutableListOf()
        val out = mutableListOf<Snapshot>()
        for (i in 0 until array.length()) {
            val obj = array.optJSONObject(i) ?: continue
            val slot = obj.optLong("slot", 0L)
            if (slot <= 0L) continue
            out += Snapshot(
                phase = obj.optString("phase"),
                slotAt = slot,
                claimedAt = obj.optLong("claimedAt", 0L),
                updatedAt = obj.optLong("updatedAt", 0L),
                attempts = obj.optInt("attempts", 0),
                punch = obj.optString("punch"),
                source = obj.optString("source"),
                note = obj.optString("note")
            )
        }
        return out
    }

    private fun writeAll(context: Context, records: List<Snapshot>): Boolean {
        val array = JSONArray()
        val sorted = records.sortedByDescending { it.slotAt }
        if (sorted.size > MAX_RECORDS) {
            val dropped = sorted.drop(MAX_RECORDS)
            Log.i(TAG, "记录超过 $MAX_RECORDS 条，丢弃最旧 ${dropped.size} 条：${dropped.joinToString { "${it.slotAt}:${it.phase}" }}")
        }
        sorted.take(MAX_RECORDS).forEach { r ->
            array.put(
                JSONObject().apply {
                    put("phase", r.phase)
                    put("slot", r.slotAt)
                    put("claimedAt", r.claimedAt)
                    put("updatedAt", r.updatedAt)
                    put("attempts", r.attempts)
                    put("punch", r.punch)
                    put("source", r.source)
                    put("note", r.note)
                }
            )
        }
        val ok = prefs(context).edit().putString(KEY_RECORDS, array.toString()).commit()
        if (!ok) Log.e(TAG, "写入执行阶段失败")
        return ok
    }

    /**
     * Writes one record. A phase may only move forward: if the stored record is already at a
     * later phase (for example "circle tap may have been sent"), the older write is ignored so a
     * concurrent caller cannot downgrade it into a re-issuable state.
     */
    private fun upsert(context: Context, record: Snapshot): Boolean = synchronized(lock) {
        val records = readAll(context)
        val index = records.indexOfFirst { it.slotAt == record.slotAt }
        if (index >= 0) {
            val current = records[index]
            if (RunStage.rank(record.phase) < RunStage.rank(current.phase)) {
                Log.w(TAG, "忽略阶段回退 ${current.phase} -> ${record.phase}")
                return@synchronized true
            }
            records[index] = record
        } else {
            records += record
        }
        writeAll(context, records)
    }

    /**
     * Records a claimed slot before the engine is asked to run it. If the engine is busy or the
     * process dies right here, the record still says "claimed, nothing sent yet" and can be
     * resumed instead of the whole shift disappearing.
     */
    fun markClaimed(context: Context, slotAt: Long, punch: String, source: String): Boolean {
        if (slotAt <= 0L) return false
        synchronized(lock) {
            val now = System.currentTimeMillis()
            val existing = find(context, slotAt)
            // Never downgrade a record whose tap may already be on screen.
            if (existing != null && RunStage.tapMaybeSent(existing.phase)) return true
            return upsert(
                context,
                Snapshot(
                    phase = RunStage.CLAIMED,
                    slotAt = slotAt,
                    claimedAt = now,
                    updatedAt = now,
                    attempts = existing?.attempts ?: 0,
                    punch = punch,
                    source = source,
                    note = ""
                )
            )
        }
    }

    /** Claims the slot for this attempt; returns false when the state could not be persisted. */
    fun begin(context: Context, slotAt: Long, punch: String, source: String): Boolean {
        if (slotAt <= 0L) return false
        synchronized(lock) {
            val now = System.currentTimeMillis()
            val existing = find(context, slotAt)
            // Only a run that reached the click stage consumes the retry budget; a run that
            // died while waking the screen or launching DingTalk may be resumed again.
            val counts = RunStage.countsAsAttempt(existing?.phase)
            return upsert(
                context,
                Snapshot(
                    phase = RunStage.STARTING,
                    slotAt = slotAt,
                    claimedAt = existing?.claimedAt ?: now,
                    updatedAt = now,
                    attempts = if (counts) (existing?.attempts ?: 0) + 1 else (existing?.attempts ?: 0),
                    punch = punch,
                    source = source,
                    note = existing?.note ?: ""
                )
            )
        }
    }

    /**
     * Persists a phase change. Returns false when the write failed, and the caller must then stop
     * before issuing a tap: an unrecorded tap could be repeated after a restart.
     */
    fun setPhase(context: Context, slotAt: Long, phase: String, note: String? = null): Boolean {
        if (slotAt <= 0L) return true
        synchronized(lock) {
            val existing = find(context, slotAt) ?: return false
            return upsert(
                context,
                existing.copy(
                    phase = phase,
                    updatedAt = System.currentTimeMillis(),
                    note = note ?: existing.note
                )
            )
        }
    }

    fun find(context: Context, slotAt: Long): Snapshot? = synchronized(lock) {
        readAll(context).firstOrNull { it.slotAt == slotAt }
    }

    /** Most recent record that still says something about a shift. */
    fun latest(context: Context): Snapshot? = synchronized(lock) {
        readAll(context).maxByOrNull { it.slotAt }
    }

    fun clear(context: Context) {
        prefs(context).edit().clear().commit()
    }

    /**
     * Resumes a slot that was claimed but never tapped. Returns the punch label when the engine
     * was handed the slot, null when nothing was resumed. A slot whose tap may already be on
     * screen is never resumed: it is left for the user to confirm.
     */
    fun resumeIfPossible(
        context: Context,
        now: Long = System.currentTimeMillis(),
        window: Long = RESUME_WINDOW_MS,
        maxAttempts: Int = MAX_ATTEMPTS_PER_SLOT
    ): String? {
        val candidate = synchronized(lock) {
            readAll(context).filter { !RunStage.finished(it.phase) }.maxByOrNull { it.slotAt }
        } ?: return null
        val decision = RunStage.decide(
            candidate.phase, now, candidate.slotAt, window, candidate.attempts, maxAttempts
        )
        if (!decision.resume) {
            // Always explain the refusal: a silent give-up is indistinguishable from "never ran".
            Log.i(TAG, "班次 ${candidate.slotAt} 不自动恢复（${candidate.phase}）：${decision.reason}")
            return null
        }
        val punch = candidate.punch.ifBlank { "上班打卡" }
        val started = com.hello.kitty.root.RootPunchRunner.start(
            context = context,
            punch = punch,
            slotAt = candidate.slotAt,
            enforceSchedule = true,
            sourceLabel = "定时打卡(恢复)",
            initialNote = "上次停在「${describe(candidate.phase)}」，尚未发出点击，继续执行",
            allowRestartFallback = true
        )
        if (!started) {
            Log.i(TAG, "恢复被拒绝：引擎正忙")
            return null
        }
        return punch
    }

    /** Human readable phase for logs and the history list. */
    fun describe(phase: String?): String = when (phase) {
        RunStage.CLAIMED -> "已领取，尚未执行"
        RunStage.STARTING -> "已启动，尚未点击"
        RunStage.ENTRY_CLICKING -> "入口点击命令已发出（结果未知）"
        RunStage.ENTRY_SENT -> "入口已点击，未到圆区"
        RunStage.CIRCLE_CLICKING -> "圆区点击命令已发出（结果未知）"
        RunStage.CIRCLE_SENT -> "圆区点击已发送，考勤待确认"
        RunStage.DONE -> "已完成"
        RunStage.FAILED -> "已失败"
        else -> "无记录"
    }
}
