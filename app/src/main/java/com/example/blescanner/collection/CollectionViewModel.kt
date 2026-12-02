package com.example.blescanner.collection

import android.app.Application
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.lifecycle.AndroidViewModel
import com.example.blescanner.SensorBleClient
import com.example.blescanner.data.ClientIdStore
import com.example.blescanner.data.SharedPreferencesStore
import com.example.blescanner.location.FusedLocationSource
import com.example.blescanner.location.InMemoryVisitRepository
import com.example.blescanner.location.VisitCoordinator

/**
 * WebView 페이지 이동과 화면 회전 동안 수집 객체를 유지한다.
 * Activity 가 완전히 끝날 때(앱 종료)만 정리되며, 이때 수집을 멈춘다 (NFR-01).
 */
class CollectionViewModel(application: Application) : AndroidViewModel(application) {
    val clientIds = ClientIdStore(SharedPreferencesStore(application))

    private val scanner = SensorBleClient(application)
    private var controllerRef: CollectionController? = null
    private val visits = VisitCoordinator(
        FusedLocationSource(application),
        InMemoryVisitRepository(),
        SystemClock::elapsedRealtimeNanos,
        { status -> controllerRef?.onVisitStatus(status) }
    )

    val controller = CollectionController(scanner, visits, HandlerScheduler()).also { controllerRef = it }

    override fun onCleared() {
        controller.shutdown()
        scanner.onObservation = null
        scanner.onScanFailed = null
        scanner.listener = null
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
