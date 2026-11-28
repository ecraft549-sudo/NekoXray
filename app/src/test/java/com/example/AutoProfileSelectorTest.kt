package com.example

import com.example.core.model.ProxyProfile
import com.example.core.model.ProxyProtocol
import com.example.core.model.SecurityType
import com.example.core.vpn.AutoProfileSelector
import com.example.core.vpn.AutoSwitchReason
import com.example.core.vpn.TunnelStatus
import com.example.core.vpn.XrayEngineState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AutoProfileSelectorTest {

    @Test
    fun `filterCandidates scopes groups excludes invalid configs and falls back if group empty`() {
        val g1Fast = ProxyProfile(
            id = 1L,
            groupId = 10L,
            name = "DE Fast",
            protocol = ProxyProtocol.SOCKS5,
            serverAddress = "198.51.100.10",
            serverPort = 1080,
            security = SecurityType.NONE,
            tlsLatencyMs = 45,
        )
        val g1Slow = ProxyProfile(
            id = 2L,
            groupId = 10L,
            name = "US Slow",
            protocol = ProxyProtocol.SOCKS5,
            serverAddress = "198.51.100.11",
            serverPort = 1080,
            security = SecurityType.NONE,
            tlsLatencyMs = 210,
        )
        val g1Invalid = ProxyProfile(
            id = 3L,
            groupId = 10L,
            name = "Broken",
            protocol = ProxyProtocol.SOCKS5,
            serverAddress = "",
            serverPort = 0,
            security = SecurityType.NONE,
        )
        val g2Fastest = ProxyProfile(
            id = 4L,
            groupId = 20L,
            name = "FI Ultra",
            protocol = ProxyProtocol.SOCKS5,
            serverAddress = "198.51.100.12",
            serverPort = 1080,
            security = SecurityType.NONE,
            tlsLatencyMs = 25,
        )
        val all = listOf(g1Fast, g1Slow, g1Invalid, g2Fastest)

        val scoped = AutoProfileSelector.filterCandidates(all, selectedGroupId = 10L, scopeCurrentGroup = true)
        assertEquals(listOf(1L, 2L), scoped.map { it.id })

        val fallback = AutoProfileSelector.filterCandidates(all, selectedGroupId = 999L, scopeCurrentGroup = true)
        assertEquals(listOf(1L, 2L, 4L), fallback.map { it.id })

        val bestInGroup = AutoProfileSelector.pickBestInitialProfile(all, preferredProfileId = 2L, selectedGroupId = 10L, scopeCurrentGroup = true)
        assertEquals(1L, bestInGroup?.id)

        val bestAll = AutoProfileSelector.pickBestInitialProfile(all, preferredProfileId = 2L, selectedGroupId = 10L, scopeCurrentGroup = false)
        assertEquals(4L, bestAll?.id)
    }

    @Test
    fun `selectProbeBatch caps count keeps active first and prioritizes fastest cached`() {
        val nodes = (1L..20L).map { idx ->
            ProxyProfile(
                id = idx,
                groupId = 1L,
                name = "Node $idx",
                protocol = ProxyProtocol.SOCKS5,
                serverAddress = "198.51.100.${idx.toInt()}",
                serverPort = 1080,
                security = SecurityType.NONE,
                tlsLatencyMs = 300 - idx.toInt() * 10,
            )
        }
        val batch = AutoProfileSelector.selectProbeBatch(nodes, activeProfileId = 1L, maxCount = 5)
        assertEquals(5, batch.size)
        assertEquals(1L, batch.first().id)
        assertTrue(batch.any { it.id == 20L })
    }

    @Test
    fun `decideSwitch applies hysteresis cooldown and immediate fast failover`() {
        val nodeA = ProxyProfile(
            id = 101L,
            name = "Node A",
            protocol = ProxyProtocol.SOCKS5,
            serverAddress = "198.51.100.21",
            serverPort = 1080,
            security = SecurityType.NONE,
        )
        val nodeB = ProxyProfile(
            id = 102L,
            name = "Node B",
            protocol = ProxyProtocol.SOCKS5,
            serverAddress = "198.51.100.22",
            serverPort = 1080,
            security = SecurityType.NONE,
        )
        val candidates = listOf(nodeA, nodeB)
        val now = 1_000_000L

        // Hysteresis prevents flapping when improvement < threshold
        val stay = AutoProfileSelector.decideSwitch(
            activeProfileId = 101L,
            candidates = candidates,
            probeResults = mapOf(101L to 100, 102L to 70),
            switchThresholdMs = 60,
            failoverEnabled = true,
            lastSwitchAtMs = 0L,
            nowMs = now,
        )
        assertEquals(AutoSwitchReason.NONE, stay.reason)
        assertNull(stay.targetProfile)

        // Faster node exceeding threshold triggers switch
        val faster = AutoProfileSelector.decideSwitch(
            activeProfileId = 101L,
            candidates = candidates,
            probeResults = mapOf(101L to 180, 102L to 80),
            switchThresholdMs = 60,
            failoverEnabled = true,
            lastSwitchAtMs = 0L,
            nowMs = now,
        )
        assertEquals(AutoSwitchReason.FASTER_NODE_FOUND, faster.reason)
        assertEquals(102L, faster.targetProfile?.id)
        assertEquals(80, faster.targetLatencyMs)

        // Normal cooldown blocks switch
        val blocked = AutoProfileSelector.decideSwitch(
            activeProfileId = 101L,
            candidates = candidates,
            probeResults = mapOf(101L to 220, 102L to 50),
            switchThresholdMs = 60,
            failoverEnabled = true,
            lastSwitchAtMs = now - 5_000L,
            nowMs = now,
        )
        assertEquals(AutoSwitchReason.NONE, blocked.reason)

        // Unreachable active node triggers immediate failover
        val failover = AutoProfileSelector.decideSwitch(
            activeProfileId = 101L,
            candidates = candidates,
            probeResults = mapOf(101L to null, 102L to 140),
            switchThresholdMs = 60,
            failoverEnabled = true,
            lastSwitchAtMs = now - 5_000L,
            nowMs = now,
        )
        assertEquals(AutoSwitchReason.FAILOVER_ACTIVE_UNREACHABLE, failover.reason)
        assertEquals(102L, failover.targetProfile?.id)

        // Failover disabled keeps current session
        val failoverOff = AutoProfileSelector.decideSwitch(
            activeProfileId = 101L,
            candidates = candidates,
            probeResults = mapOf(101L to null, 102L to 140),
            switchThresholdMs = 60,
            failoverEnabled = false,
            lastSwitchAtMs = 0L,
            nowMs = now,
        )
        assertEquals(AutoSwitchReason.NONE, failoverOff.reason)

        // All unreachable -> NONE
        val allDown = AutoProfileSelector.decideSwitch(
            activeProfileId = 101L,
            candidates = candidates,
            probeResults = mapOf(101L to null, 102L to null),
            switchThresholdMs = 60,
            failoverEnabled = true,
            lastSwitchAtMs = 0L,
            nowMs = now,
        )
        assertEquals(AutoSwitchReason.NONE, allDown.reason)
    }

    @Test
    fun `engine state tracks live auto-select metrics and resets cleanly on idle`() {
        XrayEngineState.updateStatus(
            status = TunnelStatus.CONNECTED,
            profileId = 7L,
            profileName = "Auto Node",
        )
        XrayEngineState.updateAutoSelectState(
            active = true,
            checking = false,
            currentLatencyMs = 58,
            lastCheckedAtMs = 99999L,
            lastAction = "Switched -> Auto Node (58ms)",
            incrementSwitchCount = true,
        )
        val live = XrayEngineState.state.value
        assertTrue(live.autoSelectActive)
        assertEquals(58, live.autoSelectCurrentLatencyMs)
        assertEquals(1, live.autoSelectSwitchCount)
        assertEquals("Switched -> Auto Node (58ms)", live.autoSelectLastAction)

        XrayEngineState.updateStatus(status = TunnelStatus.IDLE)
        val idle = XrayEngineState.state.value
        assertFalse(idle.autoSelectActive)
        assertNull(idle.autoSelectCurrentLatencyMs)
        assertEquals(0, idle.autoSelectSwitchCount)
        assertEquals("", idle.autoSelectLastAction)
    }

    @Test
    fun `randomized interval ranges center on selected mean and vary within A-B bounds`() {
        val presets = listOf(
            30 to (20..40),
            60 to (40..80),
            180 to (120..240),
            300 to (180..420),
        )
        val rng = kotlin.random.Random(42)
        presets.forEach { (meanSec, expectedRange) ->
            val actualRange = AutoProfileSelector.intervalRangeSeconds(meanSec)
            assertEquals(expectedRange, actualRange)
            assertEquals("Midpoint must equal target mean for ${meanSec}s", meanSec, (actualRange.first + actualRange.last) / 2)

            val samples = (1..40).map { AutoProfileSelector.nextRandomizedIntervalMs(meanSec, rng) }
            val minMs = expectedRange.first * 1000L
            val maxMs = expectedRange.last * 1000L
            assertTrue("All samples must be within [$minMs, $maxMs]", samples.all { it in minMs..maxMs })
            assertTrue("Samples must vary rather than stay fixed", samples.toSet().size > 1)
        }

        assertEquals("20–40s", AutoProfileSelector.formatIntervalRange(30))
        assertEquals("40–80s", AutoProfileSelector.formatIntervalRange(60))
        assertEquals("2–4m", AutoProfileSelector.formatIntervalRange(180))
        assertEquals("3–7m", AutoProfileSelector.formatIntervalRange(300))

        val tickSamples = (1..30).map { AutoProfileSelector.nextRandomizedHealthTickMs(180_000L, rng) }
        assertTrue(tickSamples.all { it in 12_000L..18_000L })
        assertTrue(tickSamples.toSet().size > 1)
    }

    @Test
    fun `nextLoopSleepMs lands accurately on A-B deadline without overshoot and converges to target mean`() {
        val presets = listOf(30, 60, 180, 300)
        val rng = kotlin.random.Random(1337)

        for (meanSec in presets) {
            val range = AutoProfileSelector.intervalRangeSeconds(meanSec)
            val minMs = range.first * 1000L
            val maxMs = range.last * 1000L
            val observedDurations = mutableListOf<Long>()
            var clockMs = 10_000L

            repeat(300) {
                val rolledIntervalMs = AutoProfileSelector.nextRandomizedIntervalMs(meanSec, rng)
                val cycleStartMs = clockMs
                val deadlineMs = cycleStartMs + rolledIntervalMs

                var safetyTicks = 0
                while (!AutoProfileSelector.isFullScanDue(clockMs, deadlineMs)) {
                    val sleepMs = AutoProfileSelector.nextLoopSleepMs(
                        nowElapsedMs = clockMs,
                        nextFullScanAtMs = deadlineMs,
                        fullIntervalMs = rolledIntervalMs,
                        consecutiveActiveFailures = 0,
                        failoverEnabled = true,
                        random = rng,
                    )
                    assertTrue("Sleep must be positive before deadline", sleepMs > 0L)
                    clockMs += sleepMs
                    // Simulate realistic active tunnel health probe duration (100..400ms)
                    clockMs += rng.nextLong(100L, 401L)
                    safetyTicks++
                    assertTrue("Too many health ticks in single cycle ($safetyTicks)", safetyTicks < 60)
                }

                val actualElapsedMs = clockMs - cycleStartMs
                // Actual scan time must stay strictly within [A, B + single probe time] — never overshooting by +12..18s
                assertTrue(
                    "Mean ${meanSec}s cycle fired too early: ${actualElapsedMs}ms < ${minMs}ms",
                    actualElapsedMs >= minMs,
                )
                assertTrue(
                    "Mean ${meanSec}s cycle overshot upper bound B=${maxMs}ms: actual=${actualElapsedMs}ms",
                    actualElapsedMs <= maxMs + 500L,
                )
                observedDurations.add(actualElapsedMs)
            }

            val empiricalMeanSec = observedDurations.average() / 1000.0
            val toleranceSec = meanSec * 0.08
            assertTrue(
                "Empirical mean ${"%.2f".format(empiricalMeanSec)}s drifted from target ${meanSec}s (±${toleranceSec}s)",
                kotlin.math.abs(empiricalMeanSec - meanSec) <= toleranceSec,
            )
        }
    }

    @Test
    fun `nextLoopSleepMs fast-retries after single failure and absorbs tiny tails before deadline`() {
        val rng = kotlin.random.Random(99)

        // Single missed probe with failover enabled -> fast confirmation retry (2.5–4.0s)
        val fastRetries = (1..30).map {
            AutoProfileSelector.nextLoopSleepMs(
                nowElapsedMs = 100_000L,
                nextFullScanAtMs = 300_000L,
                fullIntervalMs = 200_000L,
                consecutiveActiveFailures = 1,
                failoverEnabled = true,
                random = rng,
            )
        }
        assertTrue(fastRetries.all { it in 2_500L..4_000L })

        // Fast retry is still clamped to remaining deadline if closer than 2.5s
        val clampedFastRetry = AutoProfileSelector.nextLoopSleepMs(
            nowElapsedMs = 100_000L,
            nextFullScanAtMs = 101_200L,
            fullIntervalMs = 30_000L,
            consecutiveActiveFailures = 1,
            failoverEnabled = true,
            random = rng,
        )
        assertEquals(1_200L, clampedFastRetry)

        // Single missed probe with failover disabled -> normal health tick (12–18s)
        val normalTick = AutoProfileSelector.nextLoopSleepMs(
            nowElapsedMs = 100_000L,
            nextFullScanAtMs = 300_000L,
            fullIntervalMs = 200_000L,
            consecutiveActiveFailures = 1,
            failoverEnabled = false,
            random = rng,
        )
        assertTrue(normalTick in 12_000L..18_000L)

        // Remaining time shorter than health tick clamps directly to exact remaining time
        val exactRemaining = AutoProfileSelector.nextLoopSleepMs(
            nowElapsedMs = 100_000L,
            nextFullScanAtMs = 107_500L,
            fullIntervalMs = 60_000L,
            consecutiveActiveFailures = 0,
            failoverEnabled = true,
            random = rng,
        )
        assertEquals(7_500L, exactRemaining)

        // Within 250ms tolerance -> already due, zero sleep
        assertTrue(AutoProfileSelector.isFullScanDue(nowElapsedMs = 109_800L, nextFullScanAtMs = 110_000L))
        assertEquals(
            0L,
            AutoProfileSelector.nextLoopSleepMs(
                nowElapsedMs = 109_800L,
                nextFullScanAtMs = 110_000L,
                fullIntervalMs = 30_000L,
            ),
        )
    }
}


