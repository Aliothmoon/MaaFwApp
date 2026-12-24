package com.aliothmoon.maafw.update

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AutoDownloadPolicyTest {

    @Test
    fun fromStored_mapsLegacyBooleansAndEnumNames() {
        assertEquals(AutoDownloadPolicy.ALWAYS, AutoDownloadPolicy.fromStored("true"))
        assertEquals(AutoDownloadPolicy.ALWAYS, AutoDownloadPolicy.fromStored(" TRUE "))
        assertEquals(AutoDownloadPolicy.ALWAYS, AutoDownloadPolicy.fromStored("ALWAYS"))
        assertEquals(AutoDownloadPolicy.WIFI_ONLY, AutoDownloadPolicy.fromStored("WIFI_ONLY"))
        assertEquals(AutoDownloadPolicy.WIFI_ONLY, AutoDownloadPolicy.fromStored("wifi_only"))
        assertEquals(AutoDownloadPolicy.OFF, AutoDownloadPolicy.fromStored("false"))
        assertEquals(AutoDownloadPolicy.OFF, AutoDownloadPolicy.fromStored("OFF"))
        assertEquals(AutoDownloadPolicy.OFF, AutoDownloadPolicy.fromStored(""))
        assertEquals(AutoDownloadPolicy.OFF, AutoDownloadPolicy.fromStored("unexpected"))
    }

    @Test
    fun allowsAutoDownload_queriesTheNetworkOnlyForWifiOnly() {
        var queries = 0
        fun network(unmetered: Boolean): () -> Boolean = { queries++; unmetered }

        assertFalse(AutoDownloadPolicy.OFF.allowsAutoDownload(network(true)))
        assertTrue(AutoDownloadPolicy.ALWAYS.allowsAutoDownload(network(false)))
        assertEquals(0, queries)

        assertTrue(AutoDownloadPolicy.WIFI_ONLY.allowsAutoDownload(network(true)))
        assertFalse(AutoDownloadPolicy.WIFI_ONLY.allowsAutoDownload(network(false)))
        assertEquals(2, queries)
    }
}
