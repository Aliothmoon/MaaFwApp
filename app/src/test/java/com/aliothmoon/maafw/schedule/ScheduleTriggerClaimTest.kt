package com.aliothmoon.maafw.schedule

import android.content.Context
import android.content.SharedPreferences
import io.mockk.every
import io.mockk.mockk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ScheduleTriggerClaimTest {

    private val prefsByName = mutableMapOf<String, FakePrefs>()
    private val context = mockk<Context> {
        every { getSharedPreferences(any(), any()) } answers {
            prefsByName.getOrPut(firstArg()) { FakePrefs() }
        }
    }

    @Test
    fun `two-phase claim allows fallback until markStarted succeeds`() {
        val t = 1_700_000_060_000L

        assertTrue(ScheduleTriggerClaim.claim(context, "s1", t))
        // claim 记了 fired，但未 markStarted，另一通道仍可接手
        assertEquals(t, prefsByName["schedule_alarm_ledger"]?.data?.get("fired:s1"))
        assertNull(ScheduleTriggerClaim.startedBy(context, "s1", t))
        assertTrue(ScheduleTriggerClaim.claim(context, "s1", t))

        // 前台服务启动成功后再 markStarted：后续重复调用被拒
        ScheduleTriggerClaim.markStarted(context, "s1", t, ScheduleTriggerSource.DAEMON)
        assertFalse(ScheduleTriggerClaim.claim(context, "s1", t))
        assertEquals(ScheduleTriggerSource.DAEMON, ScheduleTriggerClaim.startedBy(context, "s1", t))

        // 不同计划时刻（即便更早，兼容时钟回拨）仍允许认领
        assertTrue(ScheduleTriggerClaim.claim(context, "s1", t - 60_000L))
        assertNull(ScheduleTriggerClaim.startedBy(context, "s1", t - 60_000L))
    }

    @Test
    fun `prune removes stale strategy keys and source tags`() {
        val t = 1_700_000_120_000L
        ScheduleTriggerClaim.markStarted(context, "keep", t, ScheduleTriggerSource.ALARM)
        ScheduleTriggerClaim.markStarted(context, "gone", t, ScheduleTriggerSource.DAEMON_ACTIVITY)

        ScheduleTriggerClaim.prune(context, setOf("keep"))

        assertEquals(ScheduleTriggerSource.ALARM, ScheduleTriggerClaim.startedBy(context, "keep", t))
        assertNull(ScheduleTriggerClaim.startedBy(context, "gone", t))
        val startedData = prefsByName["schedule_started"]!!.data
        assertFalse(startedData.containsKey("gone"))
        assertFalse(startedData.containsKey("gone#src"))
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
}
