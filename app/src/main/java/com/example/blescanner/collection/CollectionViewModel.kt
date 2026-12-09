package com.example.blescanner.collection

import android.app.Application
import android.net.ConnectivityManager
import android.net.Network
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import com.example.blescanner.AppConfig
import com.example.blescanner.SensorBleClient
import com.example.blescanner.data.ClientIdStore
import com.example.blescanner.data.SharedPreferencesStore
import com.example.blescanner.data.api.OkHttpCampusApi
import com.example.blescanner.location.FusedLocationSource
import com.example.blescanner.location.InMemoryVisitRepository
import com.example.blescanner.location.VisitCoordinator

/**
 * WebView 페이지 이동과 화면 회전 동안 수집 객체를 유지한다.
 * Activity 가 완전히 끝날 때(앱 종료)만 정리되며, 이때 수집을 멈춘다 (NFR-01).
 */
class CollectionViewModel(application: Application) : AndroidViewModel(application) {
    val clientIds = ClientIdStore(SharedPreferencesStore(application))

    private val mainHandler = Handler(Looper.getMainLooper())
    private val api = OkHttpCampusApi(AppConfig.serverBaseUrl, clientIds::get)
    private val worker = ExecutorBackendWorker(log = { Log.w(TAG, it) })
    private val backend = ServerCollectionBackend(
        api = api,
        campusApi = api,
        sessionStore = SharedPreferencesStore(application, "campus_collection"),
        worker = worker,
        main = { task -> mainHandler.post(task) },
        log = { Log.d(TAG, it) }
    )

    private val connectivity = application.getSystemService(ConnectivityManager::class.java)
    private var observingNetwork = false
    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            mainHandler.post { if (observingNetwork) backend.onNetworkAvailable() }
        }
    }

    private val scanner = SensorBleClient(application)
    private var controllerRef: CollectionController? = null
    private val visits = VisitCoordinator(
        FusedLocationSource(application),
        InMemoryVisitRepository(),
        SystemClock::elapsedRealtimeNanos,
        { status -> controllerRef?.onVisitStatus(status) }
    )

    val controller = CollectionController(scanner, visits, HandlerScheduler(mainHandler), backend)
        .also { controllerRef = it }

    init {
        try {
            connectivity?.let {
                it.registerDefaultNetworkCallback(networkCallback)
                observingNetwork = true
            }
        } catch (error: RuntimeException) {
            Log.w(TAG, "네트워크 변경 감시를 시작하지 못했습니다.", error)
        }
    }

    override fun onCleared() {
        if (observingNetwork) {
            observingNetwork = false
            connectivity?.unregisterNetworkCallback(networkCallback)
        }
        controller.shutdown()
        backend.disableAutomaticRetries()
        // 종료 flush(남은 배치 + API-04)는 이미 큐에 들어갔고, shutdown 은 그것을 끝까지 실행한다.
        worker.shutdown()
        scanner.onObservation = null
        scanner.onReading = null
        scanner.onScanFailed = null
        scanner.listener = null
    }

    private companion object {
        const val TAG = "CollectionBackend"
    }
}

class HandlerScheduler(private val handler: Handler = Handler(Looper.getMainLooper())) : Scheduler {
    override fun postDelayed(delayMillis: Long, task: Runnable) {
        handler.postDelayed(task, delayMillis)
    }

    override fun cancel(task: Runnable) {
        handler.removeCallbacks(task)
    }
}
