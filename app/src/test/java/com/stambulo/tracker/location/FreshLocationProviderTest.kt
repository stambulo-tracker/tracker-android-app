package com.stambulo.tracker.location

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.assertFalse
import org.junit.Assert.fail
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class FreshLocationProviderTest {
    private val fix = LocationFix(47.0, 28.0, 4.5f, 1_700_000_000_123, 150)

    private class Source : SingleLocationSource {
        var permission = true
        var enabled = true
        var calls = 0
        var request: suspend () -> LocationFix? = { null }

        override fun hasPermission() = permission

        override fun isLocationEnabled() = enabled

        override suspend fun currentLocation(): LocationFix? {
            calls++
            return request()
        }
    }

    private fun provider(source: Source): FreshLocationProvider {
        var time = 100L
        return FreshLocationProvider(source, { time.also { time = 200L } })
    }

    @Test fun `fresh fix preserves measurement time and accuracy`() =
        runTest {
            val source = Source().apply { request = { fix } }
            assertEquals(FreshLocationResult.Success(fix), provider(source).get())
            assertEquals(1, source.calls)
        }

    @Test fun `timeout cancels underlying request`() =
        runTest {
            var cancelled = false
            val source =
                Source().apply {
                    request = {
                        try {
                            awaitCancellation()
                        } finally {
                            cancelled = true
                        }
                    }
                }
            val result = async { provider(source).get() }
            runCurrent()
            advanceTimeBy(29_999)
            runCurrent()
            assertFalse(result.isCompleted)
            advanceTimeBy(1)
            runCurrent()
            assertEquals(FreshLocationResult.Timeout, result.await())
            assertTrue(cancelled)
        }

    @Test fun `old monotonic timestamp is rejected despite recent wall time`() =
        runTest {
            val source = Source().apply {
                request = { fix.copy(measuredAtMillis = Long.MAX_VALUE, elapsedRealtimeNanos = 99) }
            }
            assertEquals(FreshLocationResult.StaleOrInvalid, provider(source).get())
            source.request = { fix.copy(elapsedRealtimeNanos = 201) }
            assertEquals(FreshLocationResult.StaleOrInvalid, provider(source).get())
        }

    @Test fun `two new fixes at same coordinates remain separate`() =
        runTest {
            val source = Source().apply { request = { fix } }
            val provider = provider(source)
            val first = provider.get()
            source.request = { fix.copy(elapsedRealtimeNanos = 201, measuredAtMillis = fix.measuredAtMillis + 1) }
            // A new provider shares the source but supplies a later monotonic interval.
            var clock = 200L
            val second = FreshLocationProvider(source, { clock.also { clock = 300 } }).get()
            assertEquals(FreshLocationResult.Success(fix), first)
            assertEquals(
                FreshLocationResult.Success(
                    fix.copy(elapsedRealtimeNanos = 201, measuredAtMillis = fix.measuredAtMillis + 1),
                ),
                second,
            )
            assertEquals(2, source.calls)
        }

    @Test fun `permission disabled null and provider error are distinct`() =
        runTest {
            val source = Source()
            source.permission = false
            assertEquals(FreshLocationResult.PermissionDenied, provider(source).get())
            source.permission = true
            source.enabled = false
            assertEquals(FreshLocationResult.LocationDisabled, provider(source).get())
            assertEquals(0, source.calls)
            source.enabled = true
            assertEquals(FreshLocationResult.Unavailable, provider(source).get())
            source.request = { throw SecurityException() }
            assertEquals(FreshLocationResult.PermissionDenied, provider(source).get())
            source.request = { error("gps failed") }
            assertTrue(provider(source).get() is FreshLocationResult.Error)
        }

    @Test fun `caller cancellation propagates and releases request`() =
        runTest {
            var released = false
            val source =
                Source().apply {
                    request = {
                        try {
                            awaitCancellation()
                        } finally {
                            released = true
                        }
                    }
                }
            val job = async { provider(source).get() }
            runCurrent()
            job.cancelAndJoin()
            assertTrue(job.isCancelled)
            assertTrue(released)
        }

    @Test fun `source cancellation is not turned into an error`() =
        runTest {
            val source = Source().apply { request = { throw CancellationException("cancelled") } }
            try {
                provider(source).get()
                fail("Expected cancellation")
            } catch (_: CancellationException) {
            }
        }
}
