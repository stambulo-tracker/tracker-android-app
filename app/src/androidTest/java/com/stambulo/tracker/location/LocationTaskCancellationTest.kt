package com.stambulo.tracker.location

import android.location.Location
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.google.android.gms.tasks.CancellationToken
import com.google.android.gms.tasks.TaskCompletionSource
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class LocationTaskCancellationTest {
    @Test fun cancellationReachesGoogleToken() = runBlocking {
        lateinit var token: CancellationToken
        val job = async(start = CoroutineStart.UNDISPATCHED) {
            awaitLocation { token = it; TaskCompletionSource<Location>().task }
        }
        job.cancelAndJoin()
        assertTrue(token.isCancellationRequested)
    }
}
