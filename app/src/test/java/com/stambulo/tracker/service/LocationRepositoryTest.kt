package com.stambulo.tracker.service

import com.stambulo.tracker.data.local.PendingLocationDao
import com.stambulo.tracker.data.local.PendingLocationEntity
import com.stambulo.tracker.model.LocationPoint
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LocationRepositoryTest {
    @Test
    fun `successful fresh location is not persisted and flushes older pending locations`() = runTest {
        val pending = pendingLocation(id = 1, timestamp = 10)
        val dao = FakePendingLocationDao(listOf(pending))
        val api = FakeLocationDeliveryApi()

        LocationRepository(dao, api).deliver(locationPoint(timestamp = 20))

        assertTrue(dao.inserted.isEmpty())
        assertEquals(listOf(20L, 10L), api.sent.map { it.timestamp })
        assertEquals(listOf(pending), dao.deleted)
    }

    @Test
    fun `failed fresh location is saved to pending queue`() = runTest {
        val dao = FakePendingLocationDao()
        val api = FakeLocationDeliveryApi(failAtCall = 0)
        val point = locationPoint(timestamp = 20)

        LocationRepository(dao, api).deliver(point)

        assertEquals(1, dao.inserted.size)
        assertEquals(point.timestamp, dao.inserted.single().timestamp)
        assertTrue(dao.deleted.isEmpty())
    }

    @Test
    fun `pending locations are resent in timestamp order and deleted after success`() = runTest {
        val newest = pendingLocation(id = 3, timestamp = 30)
        val oldest = pendingLocation(id = 1, timestamp = 10)
        val middle = pendingLocation(id = 2, timestamp = 20)
        val dao = FakePendingLocationDao(listOf(newest, oldest, middle))
        val api = FakeLocationDeliveryApi()

        LocationRepository(dao, api).deliver(locationPoint(timestamp = 40))

        assertEquals(listOf(40L, 10L, 20L, 30L), api.sent.map { it.timestamp })
        assertEquals(listOf(oldest, middle, newest), dao.deleted)
    }

    @Test
    fun `failed pending resend stops flush and keeps later pending locations`() = runTest {
        val first = pendingLocation(id = 1, timestamp = 10)
        val failed = pendingLocation(id = 2, timestamp = 20)
        val later = pendingLocation(id = 3, timestamp = 30)
        val dao = FakePendingLocationDao(listOf(first, failed, later))
        val api = FakeLocationDeliveryApi(failAtCall = 2)

        LocationRepository(dao, api).deliver(locationPoint(timestamp = 40))

        assertEquals(listOf(40L, 10L, 20L), api.sent.map { it.timestamp })
        assertEquals(listOf(first), dao.deleted)
        assertTrue(later !in dao.deleted)
    }

    @Test
    fun `empty pending queue does not cause an extra API call`() = runTest {
        val dao = FakePendingLocationDao()
        val api = FakeLocationDeliveryApi()

        LocationRepository(dao, api).deliver(locationPoint(timestamp = 20))

        assertEquals(1, api.sent.size)
        assertTrue(dao.deleted.isEmpty())
    }

    private fun locationPoint(timestamp: Long) = LocationPoint(
        deviceId = "device",
        latitude = 47.0,
        longitude = 28.0,
        accuracy = 4f,
        timestamp = timestamp
    )

    private fun pendingLocation(id: Long = 0, timestamp: Long) = PendingLocationEntity(
        id = id,
        deviceId = "device",
        latitude = 47.0,
        longitude = 28.0,
        accuracy = 4f,
        timestamp = timestamp
    )

    private class FakePendingLocationDao(initial: List<PendingLocationEntity> = emptyList()) : PendingLocationDao {
        private val pending = initial.toMutableList()
        val inserted = mutableListOf<PendingLocationEntity>()
        val deleted = mutableListOf<PendingLocationEntity>()

        override suspend fun insert(location: PendingLocationEntity) {
            inserted += location
            pending += location
        }

        override suspend fun getAll(): List<PendingLocationEntity> = pending.sortedBy { it.timestamp }

        override suspend fun delete(location: PendingLocationEntity) {
            deleted += location
            pending.remove(location)
        }
    }

    private class FakeLocationDeliveryApi(
        private val failAtCall: Int? = null
    ) : LocationDeliveryApi {
        val sent = mutableListOf<LocationPoint>()

        override suspend fun sendLocation(point: LocationPoint) {
            sent += point
            if (sent.lastIndex == failAtCall) {
                error("send failed")
            }
        }
    }
}
