package com.xq.assist.stats

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DeviceIdTest {

    private class MemStore : KeyValueStore {
        val map = HashMap<String, String>()
        override fun getString(key: String): String? = map[key]
        override fun putString(key: String, value: String) {
            map[key] = value
        }
    }

    private class FixedSource(private val id: String) : DeviceIdSource {
        override fun newId(): String = id
    }

    @Test
    fun generatesAndPersists() {
        val store = MemStore()
        val id = DeviceId.get(store, FixedSource("uuid-1"))
        assertEquals("uuid-1", id)
        assertEquals("uuid-1", store.map[DeviceId.KEY_DEVICE_ID])
    }

    @Test
    fun reusesPersistedIdWithoutGenerating() {
        val store = MemStore()
        store.map[DeviceId.KEY_DEVICE_ID] = "stable-id"
        var generated = 0
        val id = DeviceId.get(store) {
            generated++
            "new-id"
        }
        assertEquals("stable-id", id)
        assertEquals(0, generated)
    }

    @Test
    fun randomIdsAreUniqueUuidAndSanitized() {
        val a = RandomUuidSource().newId()
        val b = RandomUuidSource().newId()
        assertNotEquals(a, b)
        assertTrue(a.matches(Regex("[0-9a-f-]{36}")))
        assertEquals(a, MantleModels.sanitizeId(a))
    }
}
