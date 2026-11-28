package com.example.core.vpn

import com.example.core.model.ProxyProfile
import com.example.core.xray.XrayConfigBuilder

enum class AutoSwitchReason {
    NONE,
    FAILOVER_ACTIVE_UNREACHABLE,
    FASTER_NODE_FOUND,
    INITIAL_BEST_NODE,
}

data class AutoSwitchDecision(
    val targetProfile: ProxyProfile? = null,
    val targetLatencyMs: Int? = null,
    val activeLatencyMs: Int? = null,
    val reason: AutoSwitchReason = AutoSwitchReason.NONE,
)

/**
 * Pure, deterministic decision engine for Real-Time Automatic Profile Selection & Failover.
 *
 * Balances fast failover (switching immediately when the active node fails health checks)
 * with hysteresis and cooldown protection (preventing connection flapping between two healthy
 * nodes whose latencies differ by only a few milliseconds).
 */
object AutoProfileSelector {

    const val DEFAULT_MAX_CANDIDATES_PER_SCAN = 12
    const val DEFAULT_MIN_SWITCH_COOLDOWN_MS = 20_000L
    const val FAILOVER_MIN_COOLDOWN_MS = 4_000L
    const val FULL_SCAN_DEADLINE_TOLERANCE_MS = 250L
    const val FAILOVER_CONFIRM_MIN_MS = 2_500L
    const val FAILOVER_CONFIRM_MAX_MS = 4_000L
    const val TAIL_ABSORB_THRESHOLD_MS = 3_000L

    /**
     * Maps a target average check interval (in seconds) to a symmetric randomized [A..B] window
     * whose midpoint equals [meanSeconds], avoiding rigid periodic probe patterns.
     */
    fun intervalRangeSeconds(meanSeconds: Int): IntRange {
        val clamped = meanSeconds.coerceIn(15, 1800)
        return when (clamped) {
            30 -> 20..40
            60 -> 40..80
            180 -> 120..240
            300 -> 180..420
            else -> {
                val halfSpread = (clamped / 3).coerceAtLeast(5)
                val minSec = (clamped - halfSpread).coerceAtLeast(15)
                val maxSec = (clamped + halfSpread).coerceAtMost(2400)
                minSec..maxSec
            }
        }
    }

    /**
     * Draws a uniform random delay in milliseconds within the [A..B] range centered on [meanSeconds].
     */
    fun nextRandomizedIntervalMs(
        meanSeconds: Int,
        random: kotlin.random.Random = kotlin.random.Random.Default,
    ): Long {
        val range = intervalRangeSeconds(meanSeconds)
        val minMs = range.first * 1000L
        val maxMs = range.last * 1000L
        if (maxMs <= minMs) return minMs
        return random.nextLong(minMs, maxMs + 1L)
    }

    /**
     * Draws a jittered health-check tick (~15s, 12..18s) capped by the current scan interval.
     */
    fun nextRandomizedHealthTickMs(
        fullIntervalMs: Long,
        random: kotlin.random.Random = kotlin.random.Random.Default,
    ): Long {
        val jittered = random.nextLong(12_000L, 18_001L)
        return minOf(jittered, fullIntervalMs.coerceAtLeast(5_000L))
    }

    /**
     * Returns true when [nowElapsedMs] has reached [nextFullScanAtMs] (within [FULL_SCAN_DEADLINE_TOLERANCE_MS]
     * to absorb minor OS timer wake jitter).
     */
    fun isFullScanDue(
        nowElapsedMs: Long,
        nextFullScanAtMs: Long,
    ): Boolean = nextFullScanAtMs <= 0L || nowElapsedMs + FULL_SCAN_DEADLINE_TOLERANCE_MS >= nextFullScanAtMs

    /**
     * Computes the exact next loop sleep duration so that:
     * 1. After a single missed health probe (with failover enabled), re-probes quickly (2.5–4.0s)
     *    instead of waiting a full 12–18s tick to confirm node outage.
     * 2. Otherwise sleeps a jittered health-check tick (12–18s), strictly clamped to the remaining
     *    time until [nextFullScanAtMs] so full scans never overshoot the randomized [A..B] upper bound.
     * 3. Absorbs tiny remaining tails (< 3s) into the current sleep to avoid redundant double-wakes
     *    right before the full scan deadline.
     */
    fun nextLoopSleepMs(
        nowElapsedMs: Long,
        nextFullScanAtMs: Long,
        fullIntervalMs: Long,
        consecutiveActiveFailures: Int = 0,
        failoverEnabled: Boolean = true,
        random: kotlin.random.Random = kotlin.random.Random.Default,
    ): Long {
        val remainingMs = (nextFullScanAtMs - nowElapsedMs).coerceAtLeast(0L)
        if (remainingMs <= FULL_SCAN_DEADLINE_TOLERANCE_MS) return 0L
        if (failoverEnabled && consecutiveActiveFailures == 1) {
            val fastRetryMs = random.nextLong(FAILOVER_CONFIRM_MIN_MS, FAILOVER_CONFIRM_MAX_MS + 1L)
            return minOf(fastRetryMs, remainingMs)
        }
        val healthTickMs = nextRandomizedHealthTickMs(fullIntervalMs, random)
        if (remainingMs <= healthTickMs) return remainingMs
        if (remainingMs - healthTickMs < TAIL_ABSORB_THRESHOLD_MS) return remainingMs
        return healthTickMs
    }

    fun formatIntervalRange(meanSeconds: Int): String {
        val range = intervalRangeSeconds(meanSeconds)
        return if (range.first >= 60 && range.first % 60 == 0 && range.last % 60 == 0) {
            "${range.first / 60}–${range.last / 60}m"
        } else {
            "${range.first}–${range.last}s"
        }
    }

    /**
     * Returns valid profiles eligible for automatic selection, scoped to [selectedGroupId]
     * when [scopeCurrentGroup] is enabled (falling back to all valid profiles if the group is empty).
     */
    fun filterCandidates(
        allProfiles: List<ProxyProfile>,
        selectedGroupId: Long,
        scopeCurrentGroup: Boolean,
    ): List<ProxyProfile> {
        if (allProfiles.isEmpty()) return emptyList()
        val scoped = if (scopeCurrentGroup && selectedGroupId > 0L) {
            val inGroup = allProfiles.filter { it.groupId == selectedGroupId }
            inGroup.ifEmpty { allProfiles }
        } else {
            allProfiles
        }
        return scoped.filter { candidate ->
            XrayConfigBuilder.validateProfile(candidate, allProfiles).none { it.isError }
        }
    }

    /**
     * Picks up to [maxCount] profiles to benchmark in a single background cycle so large
     * subscriptions never drain battery or saturate sockets. Always keeps the active node
     * first, followed by previously fastest known nodes and untested nodes.
     */
    fun selectProbeBatch(
        candidates: List<ProxyProfile>,
        activeProfileId: Long?,
        maxCount: Int = DEFAULT_MAX_CANDIDATES_PER_SCAN,
    ): List<ProxyProfile> {
        if (candidates.size <= maxCount) return candidates
        val active = candidates.find { it.id == activeProfileId }
        val others = candidates.filter { it.id != activeProfileId }
            .sortedWith(
                compareBy<ProxyProfile> { effectiveCachedLatency(it) ?: Int.MAX_VALUE }
                    .thenBy { it.lastTestedAt ?: 0L }
            )
        return buildList(maxCount) {
            if (active != null) add(active)
            val remaining = (maxCount - size).coerceAtLeast(0)
            addAll(others.take(remaining))
        }
    }

    /**
     * Picks the best initial profile when starting a new VPN session in Auto-Select mode
     * based on cached latency (if available), falling back to [preferredProfileId].
     */
    fun pickBestInitialProfile(
        allProfiles: List<ProxyProfile>,
        preferredProfileId: Long,
        selectedGroupId: Long,
        scopeCurrentGroup: Boolean,
    ): ProxyProfile? {
        val candidates = filterCandidates(allProfiles, selectedGroupId, scopeCurrentGroup)
        if (candidates.isEmpty()) return null
        val fastestCached = candidates
            .mapNotNull { p -> effectiveCachedLatency(p)?.let { p to it } }
            .minByOrNull { it.second }
            ?.first
        return fastestCached
            ?: candidates.find { it.id == preferredProfileId }
            ?: candidates.first()
    }

    fun effectiveCachedLatency(profile: ProxyProfile): Int? =
        (profile.tlsLatencyMs ?: profile.latencyMs)?.takeIf { it > 0 }

    /**
     * Evaluates fresh latency probe results and decides whether the active tunnel should switch
     * to a better or healthy backup node.
     */
    fun decideSwitch(
        activeProfileId: Long?,
        candidates: List<ProxyProfile>,
        probeResults: Map<Long, Int?>,
        switchThresholdMs: Int = 60,
        failoverEnabled: Boolean = true,
        lastSwitchAtMs: Long = 0L,
        nowMs: Long = System.currentTimeMillis(),
        minSwitchCooldownMs: Long = DEFAULT_MIN_SWITCH_COOLDOWN_MS,
    ): AutoSwitchDecision {
        if (candidates.isEmpty()) {
            return AutoSwitchDecision(reason = AutoSwitchReason.NONE)
        }
        val activeLatency = activeProfileId?.let { probeResults[it]?.takeIf { ms -> ms > 0 } }
        val reachable = candidates
            .mapNotNull { p -> probeResults[p.id]?.takeIf { it > 0 }?.let { p to it } }
            .sortedBy { it.second }

        val best = reachable.firstOrNull()
            ?: return AutoSwitchDecision(
                activeLatencyMs = activeLatency,
                reason = AutoSwitchReason.NONE,
            )

        val activeInScope = activeProfileId != null && candidates.any { it.id == activeProfileId }
        if (!activeInScope) {
            return AutoSwitchDecision(
                targetProfile = best.first,
                targetLatencyMs = best.second,
                activeLatencyMs = activeLatency,
                reason = AutoSwitchReason.INITIAL_BEST_NODE,
            )
        }

        // Case 1: Active node failed health probe -> immediate failover (with short anti-loop guard)
        if (activeLatency == null) {
            if (!failoverEnabled) {
                return AutoSwitchDecision(activeLatencyMs = null, reason = AutoSwitchReason.NONE)
            }
            val failoverTarget = reachable.firstOrNull { it.first.id != activeProfileId }
                ?: return AutoSwitchDecision(activeLatencyMs = null, reason = AutoSwitchReason.NONE)
            val elapsedSinceSwitch = (nowMs - lastSwitchAtMs).coerceAtLeast(0L)
            if (lastSwitchAtMs > 0L && elapsedSinceSwitch < FAILOVER_MIN_COOLDOWN_MS) {
                return AutoSwitchDecision(activeLatencyMs = null, reason = AutoSwitchReason.NONE)
            }
            return AutoSwitchDecision(
                targetProfile = failoverTarget.first,
                targetLatencyMs = failoverTarget.second,
                activeLatencyMs = null,
                reason = AutoSwitchReason.FAILOVER_ACTIVE_UNREACHABLE,
            )
        }

        // Case 2: Active node is healthy and already the fastest
        if (best.first.id == activeProfileId) {
            return AutoSwitchDecision(
                activeLatencyMs = activeLatency,
                reason = AutoSwitchReason.NONE,
            )
        }

        // Case 3: Another node is healthy and faster -> apply cooldown + hysteresis threshold
        val elapsedSinceSwitch = (nowMs - lastSwitchAtMs).coerceAtLeast(0L)
        if (lastSwitchAtMs > 0L && elapsedSinceSwitch < minSwitchCooldownMs) {
            return AutoSwitchDecision(
                activeLatencyMs = activeLatency,
                reason = AutoSwitchReason.NONE,
            )
        }

        val safeThreshold = switchThresholdMs.coerceAtLeast(10)
        return if (best.second + safeThreshold <= activeLatency) {
            AutoSwitchDecision(
                targetProfile = best.first,
                targetLatencyMs = best.second,
                activeLatencyMs = activeLatency,
                reason = AutoSwitchReason.FASTER_NODE_FOUND,
            )
        } else {
            AutoSwitchDecision(
                activeLatencyMs = activeLatency,
                reason = AutoSwitchReason.NONE,
            )
        }
    }
}
