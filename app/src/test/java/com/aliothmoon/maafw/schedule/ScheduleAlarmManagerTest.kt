package com.aliothmoon.maafw.schedule

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.SharedPreferences
import android.os.SystemClock
import io.mockk.clearStaticMockk
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import io.mockk.verify
import org.junit.AfterClass
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.BeforeClass
import org.junit.Test

/** 漏触发账本：正常链挂上的触发点、闹钟到达的触发点，换新触发点时据此判漏 */
class ScheduleAlarmManagerTest {

    private val platformAlarms = mockk<AlarmManager>(relaxed = true)
    private val ledger = FakePrefs()
    private val prefsByName = mutableMapOf<String, FakePrefs>("schedule_alarm_ledger" to ledger)
    private val context = mockk<Context> {
        every { getSystemService(Context.ALARM_SERVICE) } returns platformAlarms
        every { getSharedPreferences(any(), any()) } answers {
            prefsByName.getOrPut(firstArg()) { FakePrefs() }
        }
    }
    private lateinit var alarms: ScheduleAlarmManager
    private val jobSyncStates = mutableListOf<Boolean>()

    private val hourly = ScheduleStrategy(
        id = "hourly",
        name = "Hourly",
        scheduleType = ScheduleType.INTERVAL,
        startTimeMs = System.currentTimeMillis() - 7_200_000L,
        intervalHours = 1,
    )

    @Before
    fun setUp() {
        clearStaticMockk(PendingIntent::class, SystemClock::class)
        every { PendingIntent.getBroadcast(any(), any(), any(), any()) } returns mockk(relaxed = true)
        every { SystemClock.elapsedRealtime() } returns 30L * 86_400_000L
        jobSyncStates.clear()
        alarms = ScheduleAlarmManager(context) { jobSyncStates += it }
    }

    @Test
    fun missedOnlyAfterGraceAndWhenNotFired() {
        val armed = 1_000_000_000L
        val late = armed + ScheduleAlarmManager.MISSED_GRACE_MS
        assertFalse(ScheduleAlarmManager.isMissed(0L, 0L, late + 1))
        assertFalse(ScheduleAlarmManager.isMissed(armed, 0L, late))
        assertTrue(ScheduleAlarmManager.isMissed(armed, 0L, late + 1))
        assertTrue(ScheduleAlarmManager.isMissed(armed, armed - 1, late + 1))
        assertFalse(ScheduleAlarmManager.isMissed(armed, armed, late + 1))
    }

    @Test
    fun rearmingOverAnUnfiredSlotQueuesItAsMissed() {
        val stale = System.currentTimeMillis() - 3_600_000L
        ledger.data["armed:${hourly.id}"] = stale

        alarms.scheduleNext(hourly)
        assertEquals(
            listOf(ScheduleAlarmManager.MissedTrigger(hourly.id, stale, rebooted = false)),
            alarms.drainMissed(),
        )
        assertTrue(alarms.drainMissed().isEmpty())

        // 之后别的触发点到了：照报
        ledger.data["armed:${hourly.id}"] = stale
        alarms.scheduleNext(hourly)
        alarms.markFired(hourly.id, stale + 3_600_000L)
        assertEquals(1, alarms.drainMissed().size)

        // 同一触发点晚到：不报
        alarms.markFired(hourly.id, stale - 1)
        ledger.data["armed:${hourly.id}"] = stale
        alarms.scheduleNext(hourly)
        alarms.markFired(hourly.id, stale)
        assertTrue(alarms.drainMissed().isEmpty())
    }

    @Test
    fun bootAfterTheTriggerMarksItRebooted() {
        val stale = System.currentTimeMillis() - 3_600_000L
        // 半小时前开机，触发点在那之前
        every { SystemClock.elapsedRealtime() } returns 1_800_000L
        ledger.data["armed:${hourly.id}"] = stale

        alarms.scheduleNext(hourly)

        assertEquals(listOf(ScheduleAlarmManager.MissedTrigger(hourly.id, stale, rebooted = true)), alarms.drainMissed())
    }

    /** 整批重排先撤槽位再排下一环，旧触发点要留到判完漏触发 */
    @Test
    fun rescheduleAllJudgesTheOldSlotBeforeReplacingIt() {
        val stale = System.currentTimeMillis() - 3_600_000L
        ledger.data["armed:${hourly.id}"] = stale

        alarms.rescheduleAll(listOf(hourly))

        assertEquals(1, alarms.drainMissed().size)
        assertTrue((ledger.data["armed:${hourly.id}"] as Long) > System.currentTimeMillis())
    }

    @Test
    fun disablingOrFailingToRescheduleClearsArmedSlot() {
        ledger.data["armed:${hourly.id}"] = 1L
        alarms.cancel(hourly.id)
        assertFalse(ledger.data.containsKey("armed:${hourly.id}"))

        ledger.data["armed:${hourly.id}"] = System.currentTimeMillis() + 3_600_000L
        every { platformAlarms.setExactAndAllowWhileIdle(any(), any(), any()) } throws SecurityException("revoked")
        alarms.scheduleNext(hourly)
        assertFalse(ledger.data.containsKey("armed:${hourly.id}"))
        assertTrue(alarms.drainMissed().isEmpty())
    }

    /** 编辑保存：挂着的重试补的是错过的那一次，留着；没有才撤了重排，旧触发点一起撤 */
    @Test
    fun editKeepsAPendingRetryOtherwiseRearms() {
        val now = System.currentTimeMillis()
        ledger.data["retry:${hourly.id}"] = PendingRetry(now - 60_000L, retryCount = 1, triggerMs = now + 60_000L).encode()
        ledger.data["armed:${hourly.id}"] = now - 60_000L

        alarms.replace(hourly)
        assertTrue(ledger.data.containsKey("retry:${hourly.id}"))
        assertEquals(now - 60_000L, ledger.data["armed:${hourly.id}"])

        ledger.data.remove("retry:${hourly.id}")
        alarms.replace(hourly)
        assertTrue((ledger.data["armed:${hourly.id}"] as Long) > now)
        assertTrue(alarms.drainMissed().isEmpty())
    }

    @Test
    fun forgetDropsTheWholeLedgerOfAStrategy() {
        ledger.data["armed:${hourly.id}"] = 1L
        ledger.data["parked:${hourly.id}"] = 1L
        ledger.data["fired:${hourly.id}"] = 1L
        ledger.data["delivered:${hourly.id}"] = 1L

        alarms.forget(hourly.id)

        assertTrue(ledger.data.keys.none { it.endsWith(hourly.id) })
    }

    /** 宽限期内重排换下旧触发点，返回换下的时刻并把它拨到宽限期外 */
    private fun parkThenExpire(): Long {
        val due = System.currentTimeMillis() - 30_000L
        ledger.data["armed:${hourly.id}"] = due
        assertTrue(alarms.scheduleNext(hourly))
        assertTrue(alarms.drainMissed().isEmpty())
        assertEquals(due, ledger.data["parked:${hourly.id}"])
        val expired = due - ScheduleAlarmManager.MISSED_GRACE_MS
        ledger.data["parked:${hourly.id}"] = expired
        return expired
    }

    @Test
    fun pointReplacedWithinGraceIsReportedOnceAfterGrace() {
        listOf<() -> Unit>(
            { alarms.reconcile(listOf(hourly)) },
            { alarms.rescheduleAll(listOf(hourly)) },
            { alarms.markFired(hourly.id, System.currentTimeMillis()) },
        ).forEach { settle ->
            val expired = parkThenExpire()
            settle()
            assertEquals(
                listOf(ScheduleAlarmManager.MissedTrigger(hourly.id, expired, rebooted = false)),
                alarms.drainMissed(),
            )
            alarms.rescheduleAll(listOf(hourly))
            assertTrue(alarms.drainMissed().isEmpty())
        }
    }

    @Test
    fun replacedPointThatFiredLateIsNotReported() {
        val expired = parkThenExpire()
        alarms.markFired(hourly.id, expired)
        alarms.rescheduleAll(listOf(hourly))
        alarms.reconcile(listOf(hourly))
        assertTrue(alarms.drainMissed().isEmpty())
    }

    @Test
    fun reconcileActionCoversAllStates() {
        val now = 1_000_000_000L
        val grace = ScheduleAlarmManager.MISSED_GRACE_MS

        assertEquals(
            ScheduleAlarmManager.ReconcileAction.REPAIR,
            ScheduleAlarmManager.reconcileAction(0L, 0L, now, hasPendingIntent = false),
        )
        assertEquals(
            ScheduleAlarmManager.ReconcileAction.REPAIR,
            ScheduleAlarmManager.reconcileAction(now - grace - 1, 0L, now, hasPendingIntent = true),
        )
        // 刚过点但在宽限期内（等待 ROM 延迟投递） -> 保持不动，严禁误杀
        assertEquals(
            ScheduleAlarmManager.ReconcileAction.KEEP,
            ScheduleAlarmManager.reconcileAction(now - 90_000L, 0L, now, hasPendingIntent = true),
        )
        assertEquals(
            ScheduleAlarmManager.ReconcileAction.KEEP,
            ScheduleAlarmManager.reconcileAction(now - grace, 0L, now, hasPendingIntent = false),
        )
        // 已 markFired 但未完成下次续排 -> 补挂
        assertEquals(
            ScheduleAlarmManager.ReconcileAction.REPAIR,
            ScheduleAlarmManager.reconcileAction(now - 30_000L, now - 30_000L, now, hasPendingIntent = false),
        )
        assertEquals(
            ScheduleAlarmManager.ReconcileAction.KEEP,
            ScheduleAlarmManager.reconcileAction(now + 60_000L, 0L, now, hasPendingIntent = true),
        )
        assertEquals(
            ScheduleAlarmManager.ReconcileAction.REPAIR,
            ScheduleAlarmManager.reconcileAction(now + 60_000L, 0L, now, hasPendingIntent = false),
        )
    }

    @Test
    fun reconcileRepairsBrokenStrategies_andKeepsHealthyDelayedOrPendingRetryAlarms() {
        val now = System.currentTimeMillis()
        val missed = hourly.copy(id = "missed", startTimeMs = now - 7_200_000L)
        val inGrace = hourly.copy(id = "in-grace", startTimeMs = now - 7_200_000L)
        val healthy = hourly.copy(id = "healthy", startTimeMs = now + 3_600_000L)
        val firedUnrearmed = hourly.copy(id = "fired-stuck", startTimeMs = now - 7_200_000L)
        val wipedPending = hourly.copy(id = "wiped-pi", startTimeMs = now + 3_600_000L)
        val retryAlive = hourly.copy(id = "retry-alive", startTimeMs = now - 7_200_000L)
        val retryWiped = hourly.copy(id = "retry-wiped", startTimeMs = now - 7_200_000L)
        val disabledStale = hourly.copy(id = "disabled", enabled = false)

        val slots = mutableMapOf<Int, PendingIntent>()
        fun slotFor(id: String): PendingIntent =
            slots.getOrPut(id.hashCode() and 0x7FFFFFFF) { mockk(relaxed = true) }

        val wipedCodes = setOf(
            "wiped-pi".hashCode() and 0x7FFFFFFF,
            "retry-wiped".hashCode() and 0x7FFFFFFF,
        )
        every { PendingIntent.getBroadcast(any(), any(), any(), any()) } answers {
            val code = secondArg<Int>()
            val flags = arg<Int>(3)
            val noCreate = (flags and PendingIntent.FLAG_NO_CREATE) != 0
            if (noCreate && code in wipedCodes) null else slots.getOrPut(code) { mockk(relaxed = true) }
        }

        ledger.data["armed:missed"] = now - 3_600_000L
        ledger.data["armed:in-grace"] = now - 90_000L
        ledger.data["armed:healthy"] = now + 3_600_000L
        ledger.data["armed:fired-stuck"] = now - 60_000L
        ledger.data["fired:fired-stuck"] = now - 60_000L
        ledger.data["armed:wiped-pi"] = now + 3_600_000L
        ledger.data["armed:retry-alive"] = now - 60_000L
        ledger.data["retry:retry-alive"] = PendingRetry(now - 60_000L, retryCount = 1, triggerMs = now + 30_000L).encode()
        ledger.data["armed:retry-wiped"] = now - 60_000L
        ledger.data["retry:retry-wiped"] = PendingRetry(now - 60_000L, retryCount = 2, triggerMs = now + 30_000L).encode()
        ledger.data["armed:disabled"] = now + 3_600_000L

        val repaired = alarms.reconcile(
            listOf(missed, inGrace, healthy, firedUnrearmed, wipedPending, retryAlive, retryWiped, disabledStale),
        )
        // missed + fired-stuck + wiped-pi + retry-wiped = 4
        assertEquals(4, repaired)

        // 仅 missed 入队漏触发
        assertEquals(listOf("missed"), alarms.drainMissed().map { it.strategyId })
        assertFalse(alarms.hasPendingMissed())

        // 宽限期、健康未来策略、在途重试绝不能被撤掉或重挂
        verify(exactly = 0) { platformAlarms.cancel(slotFor("in-grace")) }
        verify(exactly = 0) { platformAlarms.setExactAndAllowWhileIdle(any(), any(), slotFor("in-grace")) }
        verify(exactly = 0) { platformAlarms.cancel(slotFor("healthy")) }
        verify(exactly = 0) { platformAlarms.setExactAndAllowWhileIdle(any(), any(), slotFor("healthy")) }
        verify(exactly = 0) { platformAlarms.cancel(slotFor("retry-alive")) }
        verify(exactly = 0) { platformAlarms.setExactAndAllowWhileIdle(any(), any(), slotFor("retry-alive")) }

        // 受损四条全部补挂，禁用残留被清理
        verify(exactly = 1) { platformAlarms.setExactAndAllowWhileIdle(any(), any(), slotFor("missed")) }
        verify(exactly = 1) { platformAlarms.setExactAndAllowWhileIdle(any(), any(), slotFor("fired-stuck")) }
        verify(exactly = 1) { platformAlarms.setExactAndAllowWhileIdle(any(), any(), slotFor("wiped-pi")) }
        verify(exactly = 1) { platformAlarms.setExactAndAllowWhileIdle(any(), any(), slotFor("retry-wiped")) }
        verify(exactly = 1) { platformAlarms.cancel(slotFor("disabled")) }
        assertFalse(ledger.data.containsKey("armed:disabled"))
        assertTrue(ledger.data.containsKey("retry:retry-wiped"))

        // 仍有启用策略 -> 巡检 Job 保持开启；全禁用后再巡检 -> 关闭
        assertTrue(jobSyncStates.last())
        alarms.reconcile(listOf(disabledStale))
        assertFalse(jobSyncStates.last())
    }

    private class FakePrefs : SharedPreferences {
        val data = mutableMapOf<String, Any?>()
        override fun getAll(): MutableMap<String, *> = data.toMutableMap()
        override fun getString(key: String, defValue: String?) = data[key] as? String ?: defValue
        override fun getStringSet(key: String, defValues: MutableSet<String>?) = defValues
        override fun getInt(key: String, defValue: Int) = data[key] as? Int ?: defValue
        override fun getLong(key: String, defValue: Long) = data[key] as? Long ?: defValue
        override fun getFloat(key: String, defValue: Float) = data[key] as? Float ?: defValue
        override fun getBoolean(key: String, defValue: Boolean) = data[key] as? Boolean ?: defValue
        override fun contains(key: String) = key in data
        override fun registerOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
        override fun unregisterOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            private val ops = mutableListOf<(MutableMap<String, Any?>) -> Unit>()
            override fun putString(key: String, value: String?) = apply { ops += { it[key] = value } }
            override fun putStringSet(key: String, values: MutableSet<String>?) = apply { ops += { it[key] = values } }
            override fun putInt(key: String, value: Int) = apply { ops += { it[key] = value } }
            override fun putLong(key: String, value: Long) = apply { ops += { it[key] = value } }
            override fun putFloat(key: String, value: Float) = apply { ops += { it[key] = value } }
            override fun putBoolean(key: String, value: Boolean) = apply { ops += { it[key] = value } }
            override fun remove(key: String) = apply { ops += { it.remove(key) } }
            override fun clear() = apply { ops += { it.clear() } }
            override fun commit(): Boolean {
                ops.forEach { it(data) }
                return true
            }

            override fun apply() {
                commit()
            }
        }
    }

    companion object {
        @JvmStatic
        @BeforeClass
        fun mockStatics() = mockkStatic(PendingIntent::class, SystemClock::class)

        @JvmStatic
        @AfterClass
        fun unmockStatics() = unmockkStatic(PendingIntent::class, SystemClock::class)
    }
}
