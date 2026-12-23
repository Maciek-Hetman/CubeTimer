package com.maciekhetman.cubetimer.data.auth

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.maciekhetman.cubetimer.data.local.CubeDatabase
import com.maciekhetman.cubetimer.data.local.entity.ConflictEntity
import com.maciekhetman.cubetimer.data.local.entity.SessionEntity
import com.maciekhetman.cubetimer.data.local.entity.SolveEntity
import com.maciekhetman.cubetimer.data.local.entity.SyncMetadataEntity
import com.maciekhetman.cubetimer.data.local.entity.SyncOutboxEntity
import com.maciekhetman.cubetimer.data.remote.AuthInterceptor
import com.maciekhetman.cubetimer.data.remote.NetworkModule
import com.maciekhetman.cubetimer.data.remote.dto.SolveSyncPayload
import com.maciekhetman.cubetimer.model.AuthState
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** CubeSync moved to a new server without its database, so every account of the old one is gone. */
@RunWith(RobolectricTestRunner::class)
class AuthManagerFormerServerTest {

    private lateinit var server: MockWebServer
    private lateinit var database: CubeDatabase
    private lateinit var storage: ThreadSafeFakeTokenStorage
    private lateinit var authManager: AuthManagerImpl
    private val syncTriggers = AtomicInteger(0)

    @Before
    fun setUp() {
        server = MockWebServer().apply { start() }
        val context: Context = ApplicationProvider.getApplicationContext()
        database = CubeDatabase.createInMemory(context)
        storage = ThreadSafeFakeTokenStorage()
        authManager = AuthManagerImpl(
            apiClient = NetworkModule.provideCubeSyncApiClient(
                NetworkModule.provideAuthApiService(
                    server.url("/").toString(),
                    OkHttpClient.Builder().addInterceptor(AuthInterceptor(storage)).build()
                )
            ),
            tokenStorage = storage,
            database = database,
            syncTrigger = { syncTriggers.incrementAndGet() },
            ioDispatcher = Dispatchers.IO,
            authScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
            autoInitialize = false
        )
    }

    @After
    fun tearDown() {
        server.shutdown()
        database.close()
    }

    private fun enqueueSession(userId: String) {
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """
                {
                    "access_token": "access-1",
                    "refresh_token": "refresh-1",
                    "token_type": "Bearer",
                    "expires_in": 900,
                    "user": {"id": "$userId", "email": "cuber@example.com", "user_role": "user", "email_verified": true}
                }
                """.trimIndent()
            )
        )
    }

    private suspend fun signIn(userId: String) {
        enqueueSession(userId)
        assertTrue(authManager.login("cuber@example.com", "ValidPassword123!") is AuthResult.Success)
    }

    private suspend fun seed(owner: String, cursor: Long) {
        database.sessionDao().insertAll(
            listOf(
                SessionEntity(id = "live-$owner", ownerId = owner, name = "Live", startedAt = TIME, version = 2),
                SessionEntity(
                    id = "deleted-$owner", ownerId = owner, name = "Deleted", startedAt = TIME, version = 3, deletedAt = TIME
                )
            )
        )
        database.solveDao().insertAll(
            listOf(
                SolveEntity(id = "a-$owner", ownerId = owner, sessionId = "live-$owner", durationMs = 9000, solvedAt = TIME, version = 4),
                SolveEntity(id = "b-$owner", ownerId = owner, sessionId = "deleted-$owner", durationMs = 9001, solvedAt = TIME, version = 1),
                SolveEntity(
                    id = "c-$owner", ownerId = owner, sessionId = "live-$owner", durationMs = 9002, solvedAt = TIME, version = 2,
                    deletedAt = TIME
                )
            )
        )
        database.syncOutboxDao().enqueue(
            SyncOutboxEntity(
                ownerId = owner, entityType = "solve", entityId = "a-$owner", action = "upsert", baseVersion = 4, clientTime = TIME
            )
        )
        database.conflictDao().insert(
            ConflictEntity(
                conflictId = "conflict-$owner", ownerId = owner, mutationId = "m-$owner", entityType = "solve",
                entityId = "a-$owner", createdAt = TIME
            )
        )
        database.syncMetadataDao().upsert(SyncMetadataEntity(ownerId = owner, cursor = cursor, deviceId = "device"))
    }

    private suspend fun solveIds(owner: String): Set<String> =
        database.solveDao().getAllActiveSolvesForOwner(owner).map { it.id }.toSet()

    private suspend fun assertUploadedAsNew(userId: String, formerOwner: String) {
        val queued = database.syncOutboxDao().getPendingMutations(userId)
        assertEquals(listOf("live-$formerOwner", "a-$formerOwner", "b-$formerOwner"), queued.map { it.entityId })
        assertEquals(setOf(0L), queued.map { it.baseVersion }.toSet())
        val sessions = queued.drop(1).associate { mutation ->
            mutation.entityId to
                NetworkModule.json.decodeFromString(SolveSyncPayload.serializer(), mutation.payloadJson!!).sessionId
        }
        assertEquals("live-$formerOwner", sessions["a-$formerOwner"])
        assertNull("a deleted session isn't uploaded", sessions["b-$formerOwner"])
    }

    @Test
    fun `solves of a lost account stay visible when startup is rejected and are uploaded by the next account`() = runBlocking {
        seed("old", cursor = 5_000)
        signIn("old")
        server.enqueue(MockResponse().setResponseCode(401).setBody("""{"error":{"code":"invalid_refresh_token"}}"""))

        authManager.initialize()

        assertTrue(authManager.authState.value is AuthState.Guest)
        assertEquals(setOf("a-old", "b-old"), solveIds("guest"))
        assertEquals(0, database.syncOutboxDao().getPendingMutations("old").size)
        assertEquals(0, database.syncOutboxDao().getPendingMutations("guest").size)

        signIn("new")
        assertEquals(setOf("a-old", "b-old"), solveIds("new"))
        assertEquals(0, solveIds("guest").size)
        assertUploadedAsNew("new", formerOwner = "old")
    }

    @Test
    fun `solves of a lost account stay visible when the session expires while the app runs`() = runBlocking {
        seed("old", cursor = 5_000)
        signIn("old")

        authManager.onSessionExpired()

        assertTrue(authManager.authState.value is AuthState.Guest)
        withTimeout(10_000) { while (solveIds("guest").isEmpty()) delay(10) }
        assertEquals(setOf("a-old", "b-old"), solveIds("guest"))
    }

    @Test
    fun `an account of the current server keeps its solves when its session is rejected`() = runBlocking {
        seed("current", cursor = 1_000_000_001)
        signIn("current")
        server.enqueue(MockResponse().setResponseCode(401).setBody("""{"error":{"code":"invalid_refresh_token"}}"""))

        authManager.initialize()

        assertTrue(authManager.authState.value is AuthState.Guest)
        assertEquals(setOf("a-current", "b-current"), solveIds("current"))
        assertEquals(0, solveIds("guest").size)
    }

    @Test
    fun `import takes over lost accounts that were signed out before, but not on sign-in`() = runBlocking {
        seed("old", cursor = 77)
        seed("other", cursor = 1_000_000_500)

        signIn("new")
        assertEquals(setOf("a-old", "b-old"), solveIds("old"))

        val triggersBefore = syncTriggers.get()
        authManager.importLocalData("new")

        assertEquals(setOf("a-old", "b-old"), solveIds("new"))
        assertEquals(setOf("a-other", "b-other"), solveIds("other"))
        assertUploadedAsNew("new", formerOwner = "old")
        assertEquals(triggersBefore + 1, syncTriggers.get())
    }

    private companion object {
        const val TIME = "2026-09-11T10:00:00.000Z"
    }
}
