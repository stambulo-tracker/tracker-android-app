# Tracker — Android Location Client

Tracker is the Android location-collection client in a personal tracking system. It captures device location, persists measurements locally, and synchronizes them with a server using a versioned HTTP API. The project focuses on reliable delivery under intermittent connectivity, Android background execution, and testable synchronization logic.

**Project status:** development prototype for controlled testing. The tracking system does not yet implement end-to-end authentication and access control. Do not connect a public demonstration to the existing deployment or use personal location data.

## Key features

- User-controlled start and stop of location tracking through an Android location foreground service.
- Location updates through Google Play services' Fused Location Provider, including permission, disabled-location and stale-location handling in the location layer.
- A persistent Room queue for measured locations with stable UUIDs and measurement timestamps.
- Batched synchronization with Tracker Server v2, including validation of server acknowledgements and rejection reasons.
- Recovery on restored connectivity and deferred, network-constrained synchronization through Android JobScheduler.
- Conditional recovery after device boot, subject to the user's tracking setting, granted permissions and Android background-execution restrictions.
- Bounded local diagnostics and tracking status in the Compose UI.

The current continuous location subscription requests balanced-power updates at a nominal ten-minute interval. Actual delivery is controlled by Android and location availability; this is not a guarantee of exact timing. Earlier adaptive tracking modes, standalone heartbeats and observer-driven commands are not part of the v2 implementation.

## System context

| Component | Responsibility |
| --- | --- |
| Tracker Android (this repository) | Captures, queues and uploads device location and state. |
| Tracker Server | Receives and stores tracking data and exposes the v2 API. |
| CareTrack | Uses Tracker Server API v2 to display device status, the last known position on an embedded MapLibre map and paginated coordinate history. |

```mermaid
flowchart LR
    T[Tracker Android] -->|Device state and queued locations| S[Tracker Server v2]
    S -->|Acknowledgements and rejection reasons| T
    C[CareTrack Android] -->|Device and location queries| S
    S -->|Device status and paginated history| C
```

All three components now implement the v2 API contract. CareTrack retrieves device status and location history from the backend; it does not issue remote tracking-mode commands or control measurement frequency. Full three-component end-to-end verification and production-readiness work remain in progress.

## Architecture

Tracker is a single-module Android application with separate packages for location acquisition, local storage, synchronization, service lifecycle and diagnostics. Interfaces and injectable dependencies allow the location and synchronization logic to be exercised independently of the production Android services.

```mermaid
flowchart TD
    UI[Compose activity] --> FS[TrackerService]
    FL[Fused Location Provider] --> FS
    FS --> TC[TrackingCycle]
    TC --> DB[(Room location queue)]
    TC --> SC[SyncCoordinator]
    DB <--> SC
    NET[Network recovery] --> FS
    JOB[DeferredSyncJob] -->|Tracking enabled and service not running| SC
    SC --> CLIENT[SyncClient / Ktor]
    CLIENT <-->|v2 sync requests and responses| API[Tracker Server]
    FS --> DIAG[Local diagnostics]
    SC --> DIAG
```

### Main components

| Component | Responsibility |
| --- | --- |
| `MainActivity` | Compose UI, tracking controls, permission flow and status. |
| `TrackerService` | Location foreground service, update lifecycle and network-recovery handling. |
| `FusedLocationUpdates`, `FreshLocationProvider` | Continuous location subscription and testable fresh-location acquisition/validation. |
| `TrackingCycle` | Coordinates device-state collection, location validation, persistence, synchronization and cleanup. |
| `TrackerDatabase`, `LocationQueueDao` | Room-backed measurement queue and diagnostic event storage. |
| `SyncCoordinator` | Bounded batching, serialized synchronization and transactional application of server results. |
| `SyncClient` | Serialization, HTTP transport, response validation and typed synchronization outcomes. |
| `DeferredSyncJob`, `TrackingBootReceiver` | OS-managed recovery and conditional restart. |
| `TrackerDiagnostics` | Best-effort, bounded diagnostic journal. |

## Synchronization and reliability

The design persists measurements before attempting network delivery. A temporary network or backend failure does not by itself confirm delivery or delete pending measurements.

```mermaid
sequenceDiagram
    participant L as Location source
    participant Q as Room queue
    participant C as Sync coordinator
    participant S as Server v2
    L->>Q: Persist measurement with UUID
    C->>Q: Read pending batch
    C->>S: Sync device state and locations
    alt Valid server response
        S-->>C: Acknowledged IDs and rejected IDs
        C->>Q: Apply confirmed results transactionally
    else Network or protocol failure
        S-->>C: Failure or invalid response
        Note over Q,C: Pending records remain for retry
    end
```

- Requests contain at most 500 points and fit the configured 1 MiB request limit.
- Retries preserve original measurement IDs and values so the server can identify repeated uploads.
- The sync client validates that the response accounts for every submitted ID exactly once.
- Acknowledged records are removed; expired records and permanent rejection reasons are handled separately from retryable failures.
- Local pending measurements have a 30-day retention policy. This bounds local storage duration but is not a claim that every measurement will reach the server.
- A process-level mutex coordinates synchronization between the foreground service and deferred job.

### Background execution and recovery

The foreground service processes eligible location updates, persists each measurement before synchronization, and can retry queued points on network recovery after a failed or deferred attempt. The client requests updates at a nominal ten-minute interval; actual callbacks may be delayed or unavailable under Android background-execution and manufacturer-specific power restrictions.

`DeferredSyncJob` requests a network-constrained periodic job at a nominal 15-minute interval and does not collect new locations. In the current implementation on `main`, it attempts synchronization only while tracking is enabled and the foreground service is not running. Android may defer the job, so the interval is not a recovery deadline.

A backend restart can occur without a connectivity change. With the current service active, queued data may therefore wait until another eligible location update or a recovery event triggers synchronization. Independent draining of pending locations while the service is running is proposed in [PR #11](https://github.com/stambulo-tracker/tracker-android-app/pull/11); it is not part of the current `main` implementation. The recovery behavior still requires physical-device verification, particularly with Xiaomi power management, the screen off and USB disconnected.

## Technology stack

| Area | Technology |
| --- | --- |
| Android | Kotlin, Android SDK, Jetpack Compose, Material 3 |
| Location | Google Play services Location, Fused Location Provider |
| Background execution | Location foreground service, JobScheduler, ConnectivityManager |
| Persistence | Room, SQLite, KSP |
| Networking | Ktor Client (OkHttp), Kotlinx Serialization |
| Concurrency | Kotlin Coroutines, structured cancellation, Mutex |
| Testing | JUnit 4, kotlinx-coroutines-test, Ktor MockEngine, Android instrumentation, Room test scenarios |
| Tooling | Gradle Kotlin DSL, version catalog, Detekt, Android Lint, GitHub Actions |

Exact dependency versions are maintained in [`gradle/libs.versions.toml`](gradle/libs.versions.toml).

## Build and verification

### Prerequisites

- Android Studio with support for the configured Android Gradle Plugin.
- Android SDK platform 37 (compileSdk and targetSdk); Android 10 (API 29) or later for installation.
- JDK 21 to bootstrap Gradle, as used in CI. The checked-in daemon JVM criteria request JDK 25 and configure toolchain resolution.
- A test device or emulator with Google Play services for location acquisition.

Clone the repository, open the root directory in Android Studio and complete Gradle sync. Use the checked-in Gradle wrapper.

```bash
./gradlew assembleDebug
./gradlew testDebugUnitTest
```

On Windows, use `gradlew.bat` instead of `./gradlew`.

### Run against an isolated test backend

The app accepts a build-time Gradle property named `trackerV2BaseUrl`. Set it to the base URL of your own isolated Tracker Server v2 installation; the client appends the `/api/v2/sync` path. Do not include an API path in the base URL.

```bash
./gradlew assembleDebug -PtrackerV2BaseUrl=https://tracker-test.example.invalid
```

The example domain is deliberately non-resolving. Replace it with your authorized test endpoint before running the app. Use trusted HTTPS and synthetic emulator locations; the existing debug-only cleartext configuration does not permit arbitrary HTTP hosts. Do not weaken release network security to make a demo work.

Install the resulting debug APK or use Android Studio with the same Gradle property. Grant the required location and notification permissions, and start tracking explicitly from the app. Background operation depends on the Android version, location settings and user-granted permissions. Stop tracking when the test is complete.

## Testing and continuous integration

The repository includes unit and instrumentation tests for:

- Location freshness and validation, including cancellation of location requests.
- Device metadata and location queue models.
- HTTP synchronization, malformed responses and server acknowledgement handling.
- Tracking cycle, service startup and network recovery.
- Room queue behavior, synchronization coordinator and service/cycle integration.

[Android CI](.github/workflows/android-ci.yml) runs three jobs on pushes and pull requests targeting `main`: unit tests, Android Lint and debug APK build.

```bash
./gradlew testDebugUnitTest lintDebug assembleDebug
```

With a compatible emulator or connected device, run instrumentation tests separately:

```bash
./gradlew connectedDebugAndroidTest
```

Detekt is configured in the project but is not part of the current CI workflow. Device-based instrumentation tests are also not included in the current CI workflow.

## Limitations and planned improvements

- Authentication, device authorization and protected handling of location data.
- A safe demonstration build that does not default to the existing deployment.
- Fully repeatable cross-component integration tests against Tracker Server v2.
- Independent recovery of queued data when the foreground service remains active and the backend becomes available without a network change (open PR #11 at the time of writing).
- Broader device and Android-version verification for background execution and recovery, including device-specific battery-management restrictions.
- Sanitized screenshots and a demonstration using synthetic test locations.

## About

Personal engineering project by Anatolie Stambulo, focused on Kotlin/Android background execution, resilient client-server synchronization, persistence, geolocation and automated testing.

No open-source license is currently specified in this repository.
