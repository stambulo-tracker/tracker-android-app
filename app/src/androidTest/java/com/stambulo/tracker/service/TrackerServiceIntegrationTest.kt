package com.stambulo.tracker.service

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import android.Manifest
import com.stambulo.tracker.MainActivity
import com.stambulo.tracker.location.FreshLocationResult
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

@RunWith(AndroidJUnit4::class)
class TrackerServiceIntegrationTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()

    @After fun clean() {
        context.stopService(Intent(context, TrackerService::class.java))
        TrackingAlarm(context).cancel()
        context.getSharedPreferences("v2_scheduler", Context.MODE_PRIVATE).edit().clear().commit()
        TrackerService.testCycleFactory = null
    }

    @Test fun immediateCycleAlarmAndStoppedProcess() {
        InstrumentationRegistry.getInstrumentation().uiAutomation.grantRuntimePermission(context.packageName, Manifest.permission.ACCESS_FINE_LOCATION)
        InstrumentationRegistry.getInstrumentation().uiAutomation.grantRuntimePermission(context.packageName, Manifest.permission.ACCESS_COARSE_LOCATION)
        val cycles = AtomicInteger()
        val initial = CountDownLatch(1)
        val second = CountDownLatch(1)
        TrackerService.testCycleFactory = {
            TrackingCycle(
                { SyncDeviceState("test", "test", 80) },
                { if (cycles.incrementAndGet() == 1) initial.countDown() else second.countDown(); FreshLocationResult.Timeout },
                {}, { SyncCycleResult.Complete }, { 0 }
            )
        }
        ActivityScenario.launch(MainActivity::class.java).use {
            assertTrue(initial.await(15, TimeUnit.SECONDS))
            val deadline = System.currentTimeMillis() + 15_000
            while (TrackerService.serviceStatus.value.lastCycle == null && System.currentTimeMillis() < deadline) Thread.sleep(25)
            assertNotNull(TrackerService.serviceStatus.value.lastCycle)
            val pending = PendingIntent.getBroadcast(context, 0, Intent(context, TrackingAlarmReceiver::class.java),
                PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE)
            assertNotNull(pending)
            assertTrue(TrackerService.serviceStatus.value.running)
            assertTrue(TrackerService.deliverAlarm(android.os.SystemClock.elapsedRealtime()))
            assertTrue(second.await(15, TimeUnit.SECONDS))
            context.stopService(Intent(context, TrackerService::class.java))
            val stoppedBy = System.currentTimeMillis() + 15_000
            while (TrackerService.serviceStatus.value.running && System.currentTimeMillis() < stoppedBy) Thread.sleep(25)
            assertFalse(TrackerService.serviceStatus.value.running)
            assertFalse(TrackerService.deliverAlarm(android.os.SystemClock.elapsedRealtime()))
        }
    }

    @Test fun bootRecoveryLogicRestoresAlarmWithoutStartingService() {
        val alarm = TrackingAlarm(context)
        alarm.enable(); alarm.cancel()
        assertTrue(restoreScheduleAfterBoot(context))
        val pending = PendingIntent.getBroadcast(context, 0, Intent(context, TrackingAlarmReceiver::class.java),
            PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE)
        assertNotNull(pending)
        assertFalse(TrackerService.serviceStatus.value.running)
    }

    @Test fun schedulingCanBeCancelledAndRearmed() {
        val alarm = TrackingAlarm(context)
        alarm.enable(); alarm.initialize()
        fun pending() = PendingIntent.getBroadcast(context, 0, Intent(context, TrackingAlarmReceiver::class.java),
            PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE)
        assertTrue(alarm.isEnabled()); assertNotNull(pending())
        alarm.cancel(); assertNull(pending())
        alarm.initialize(); assertNotNull(pending())
        assertEquals(600_000L, TrackingAlarm.INTERVAL_MILLIS)
    }

    @Test fun earlyAndRepeatedAlarmSignalsAreRejectedBeforeOneAcceptance() {
        val alarm = TrackingAlarm(context)
        context.getSharedPreferences("v2_scheduler", Context.MODE_PRIVATE)
            .edit().putLong("next_due", 600_000L).commit()

        val early = alarm.handleSignal(plannedDue = 600_000L, actualAlarmReceivedAt = 570_000L)
        assertFalse(early.accepted)
        assertEquals("early", early.reason)
        assertEquals(600_000L, early.nextDue)

        val repeatedEarly = alarm.handleSignal(plannedDue = 600_000L, actualAlarmReceivedAt = 590_000L)
        assertFalse(repeatedEarly.accepted)
        assertEquals(600_000L, repeatedEarly.nextDue)

        val accepted = alarm.handleSignal(plannedDue = 600_000L, actualAlarmReceivedAt = 600_000L)
        assertTrue(accepted.accepted)
        assertEquals(1_200_000L, accepted.nextDue)

        val duplicate = alarm.handleSignal(plannedDue = 600_000L, actualAlarmReceivedAt = 900_000L)
        assertFalse(duplicate.accepted)
        assertEquals("stale_or_duplicate", duplicate.reason)
        assertEquals(1_200_000L, duplicate.nextDue)
    }
}
