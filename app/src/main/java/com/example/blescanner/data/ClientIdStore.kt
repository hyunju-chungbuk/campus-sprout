package com.example.blescanner.data

import android.content.Context
import java.util.UUID

/** Android 없이 클라이언트 ID 로직을 테스트할 수 있게 하는 최소한의 키-값 저장소. */
interface KeyValueStore {
    fun getString(key: String): String?
    fun putString(key: String, value: String)
}

class SharedPreferencesStore(context: Context, name: String = "campus_client") : KeyValueStore {
    private val prefs = context.applicationContext.getSharedPreferences(name, Context.MODE_PRIVATE)
    override fun getString(key: String): String? = prefs.getString(key, null)
    override fun putString(key: String, value: String) {
        // 첫 요청이 ID 를 쓰기 전에 확실히 저장되도록 commit() 을 쓴다.
        prefs.edit().putString(key, value).commit()
    }
}

/** X-Client-Id 를 한 번만 만들고, 앱이 설치되어 있는 동안 같은 값을 돌려준다. */
class ClientIdStore(
    private val store: KeyValueStore,
    private val newId: () -> String = { UUID.randomUUID().toString() }
) {
    @Volatile private var cached: String? = null

    fun get(): String {
        cached?.let { return it }
        synchronized(this) {
            cached?.let { return it }
            val id = store.getString(KEY)?.takeIf { it.isNotBlank() } ?: newId().also {
                store.putString(KEY, it)
            }
            cached = id
            return id
        }
    }

    private companion object {
        const val KEY = "client_id"
    }
}
