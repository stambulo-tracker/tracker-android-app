package com.stambulo.tracker.service

import android.Manifest
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.stambulo.tracker.MainActivity
import com.stambulo.tracker.location.LocationFix
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(AndroidJUnit4::class)
class TrackerServiceIntegrationTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()

    @After
    fun clean() {
        TrackingPreferences(context).setEnabled(false)
        context.stopService(Intent(context, TrackerService::class.java))
        DeferredSyncJob.cancel(context)
        TrackerService.testCycleFactory = null
        TrackerService.testLocationSubscription = null
    }

    @Test
    fun subscriptionStartsCycleAndClosesWhenServiceStops() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.uiAutomation.grantRuntimePermission(context.packageName, Manifest.permission.ACCESS_FINE_LOCATION)
        instrumentation.uiAutomation.grantRuntimePermission(context.packageName, Manifest.permission.ACCESS_COARSE_LOCATION)
        val subscribed = CountDownLatch(1)
        val syncCompleted = CountDownLatch(1)
        val closed = CountDownLatch(1)
        lateinit var emit: (LocationFix) -> Unit
        TrackerService.testLocationSubscription = { onFix, _ ->
            emit = onFix
            subscribed.countDown()
            AutoCloseable { closed.countDown() }
        }
        TrackerService.testCycleFactory = {
            TrackingCycle(
                deviceState = { SyncDeviceState("test", "test", 80) },
                persist = {},
                synchronize = {
                    syncCompleted.countDown()
                    SyncCycleResult.Complete
                },
                cleanup = { 0 },
            )
        }
        TrackingPreferences(context).setEnabled(true)
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            assertTrue(subscribed.await(15, TimeUnit.SECONDS))
            scenario.onActivity {
                emit(LocationFix(47.0, 27.9, 10f, System.currentTimeMillis(), SystemClock.elapsedRealtimeNanos()))
            }
            assertTrue(syncCompleted.await(15, TimeUnit.SECONDS))
            context.stopService(Intent(context, TrackerService::class.java))
            assertTrue(closed.await(15, TimeUnit.SECONDS))
        }
    }
}
