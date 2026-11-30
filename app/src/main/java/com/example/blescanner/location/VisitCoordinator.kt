package com.example.blescanner.location

import kotlin.math.abs

// Capture quality defaults for the location prototype.
data class MatchSettings(
    val maxAccuracyMeters: Float = 30f,
    val maxSkewNanos: Long = 5_000_000_000L
) {
    init {
        require(maxAccuracyMeters.isFinite() && maxAccuracyMeters > 0 && maxSkewNanos > 0)
    }
}

enum class VisitStatus {
    WAITING, RECORDED, NO_FIX, LOW_ACCURACY, PERMISSION, DISABLED, UNAVAILABLE
}

/** All events and lifecycle calls are serialized by the caller. */
class VisitCoordinator(
    private val source: LocationSource,
    private val repository: VisitRepository,
    private val nowNanos: () -> Long,
    private val onStatus: (VisitStatus) -> Unit,
    private val settings: MatchSettings = MatchSettings()
) {
    private val pending = mutableMapOf<BleSensorIdentity, SensorObservation>()
    private val fixes = mutableListOf<LocationFix>()
    private var active = false
    private var generation = 0L
    private var startedAt = 0L
    private var latestFix: LocationFix? = null
    private var lastStatus: VisitStatus? = null

    fun start() {
        if (active) return
        startedAt = nowNanos()
        active = true
        val session = ++generation
        publish(VisitStatus.WAITING)
        source.start(
            onFixes = { if (active && generation == session) acceptFixes(it) },
            onFailure = {
                if (active && generation == session) {
                    stop()
                    publish(
                        when (it) {
                            LocationFailure.PERMISSION -> VisitStatus.PERMISSION
                            LocationFailure.DISABLED -> VisitStatus.DISABLED
                            LocationFailure.UNAVAILABLE -> VisitStatus.UNAVAILABLE
                        }
                    )
                }
            }
        )
    }

    fun stop() {
        if (!active) return
        active = false
        pending.clear()
        fixes.clear()
        latestFix = null
        lastStatus = null
        source.stop()
    }

    fun observe(observation: SensorObservation) {
        val now = nowNanos()
        if (!active || observation.sensor.name.isBlank() ||
            observation.elapsedNanos !in startedAt..now ||
            now - observation.elapsedNanos > settings.maxSkewNanos
        ) return

        expire(now)
        if (!recordMatch(observation)) {
            val previous = pending[observation.sensor]
            if (previous == null || observation.elapsedNanos > previous.elapsedNanos) {
                pending[observation.sensor] = observation
            }
        } else {
            pending.remove(observation.sensor)
        }
    }

    fun tick(): Boolean {
        if (!active) return false
        val now = nowNanos()
        expire(now)
        if (now - (latestFix?.elapsedNanos ?: startedAt) > settings.maxSkewNanos) {
            publish(VisitStatus.NO_FIX)
        }
        return true
    }

    private fun acceptFixes(batch: List<LocationFix>) {
        val now = nowNanos()
        val freshFixes = batch.filter {
            it.elapsedNanos in startedAt..now && now - it.elapsedNanos <= settings.maxSkewNanos
        }
        if (freshFixes.isEmpty()) return

        expire(now)
        val newest = freshFixes.maxWith(
            compareBy<LocationFix> { it.elapsedNanos }.thenBy { isUsable(it) }
        )
        val previous = latestFix
        if (previous == null || newest.elapsedNanos > previous.elapsedNanos ||
            newest.elapsedNanos == previous.elapsedNanos && isUsable(newest)
        ) {
            latestFix = newest
        }

        val usable = freshFixes.filter(::isUsable)
        fixes.addAll(usable)
        if (usable.isNotEmpty()) {
            // Compare all locations in this delivery before consuming pending observations.
            val iterator = pending.values.iterator()
            while (iterator.hasNext()) {
                if (recordMatch(iterator.next())) iterator.remove()
            }
            if (fixes.size > MAX_CACHED_FIXES) {
                fixes.sortWith(
                    compareByDescending<LocationFix> { it.elapsedNanos }.thenBy { it.accuracyMeters }
                )
                fixes.subList(MAX_CACHED_FIXES, fixes.size).clear()
            }
        }

        if (latestFix?.let(::isUsable) != true) {
            publish(VisitStatus.LOW_ACCURACY)
        } else if (lastStatus != VisitStatus.RECORDED) {
            publish(VisitStatus.WAITING)
        }
    }

    private fun isUsable(fix: LocationFix): Boolean =
        fix.accuracyMeters?.let { it in 0f..settings.maxAccuracyMeters } == true

    private fun expire(now: Long) {
        fixes.removeAll { now - it.elapsedNanos > settings.maxSkewNanos }
        pending.values.removeAll { now - it.elapsedNanos > settings.maxSkewNanos }
    }

    private fun recordMatch(observation: SensorObservation): Boolean {
        val fix = fixes.minWithOrNull(
            compareBy<LocationFix> { abs(it.elapsedNanos - observation.elapsedNanos) }
                .thenBy { it.accuracyMeters }
        ) ?: return false
        if (repository.record(SensorVisit(observation, fix))) publish(VisitStatus.RECORDED)
        return true
    }

    private fun publish(status: VisitStatus) {
        if (lastStatus == status) return
        lastStatus = status
        onStatus(status)
    }

    private companion object {
        const val MAX_CACHED_FIXES = 32
    }
}
