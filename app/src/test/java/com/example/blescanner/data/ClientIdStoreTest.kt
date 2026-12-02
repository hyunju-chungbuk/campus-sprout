package com.example.blescanner.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class ClientIdStoreTest {
    private class MapStore : KeyValueStore {
        val values = mutableMapOf<String, String>()
        var writes = 0
        override fun getString(key: String) = values[key]
        override fun putString(key: String, value: String) {
            writes++
            values[key] = value
        }
    }

    @Test fun createsIdOnceAndReturnsSameValue() {
        val store = MapStore()
        var generated = 0
        val ids = ClientIdStore(store) { "id-${++generated}" }
        assertEquals("id-1", ids.get())
        assertEquals("id-1", ids.get())
        assertEquals(1, generated)
        assertEquals(1, store.writes)
    }

    @Test fun idSurvivesNewInstance() {
        val store = MapStore()
        val first = ClientIdStore(store).get()
        // 앱 재시작 흉내: 새 객체, 같은 SharedPreferences.
        val second = ClientIdStore(store) { error("must not generate a new ID") }.get()
        assertEquals(first, second)
    }

    @Test fun defaultIdsAreUuidsAndDifferPerInstall() {
        val a = ClientIdStore(MapStore()).get()
        val b = ClientIdStore(MapStore()).get()
        assertNotEquals(a, b)
        assertEquals(a, java.util.UUID.fromString(a).toString())
    }

    @Test fun blankStoredValueIsReplaced() {
        val store = MapStore().apply { values["client_id"] = " " }
        assertEquals("fresh", ClientIdStore(store) { "fresh" }.get())
        assertEquals("fresh", store.values["client_id"])
    }
}
