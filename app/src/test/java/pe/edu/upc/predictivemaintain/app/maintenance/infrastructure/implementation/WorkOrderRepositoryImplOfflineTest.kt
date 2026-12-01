package pe.edu.upc.predictivemaintain.app.maintenance.infrastructure.implementation

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import okhttp3.MultipartBody
import okhttp3.ResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import pe.edu.upc.predictivemaintain.app.core.error.AppError
import pe.edu.upc.predictivemaintain.app.core.error.Outcome
import pe.edu.upc.predictivemaintain.app.core.network.ErrorParser
import pe.edu.upc.predictivemaintain.app.iam.domain.entity.AuthSession
import pe.edu.upc.predictivemaintain.app.iam.domain.valueobject.AccessToken
import pe.edu.upc.predictivemaintain.app.iam.domain.valueobject.Role
import pe.edu.upc.predictivemaintain.app.iam.domain.valueobject.TenantId
import pe.edu.upc.predictivemaintain.app.iam.domain.valueobject.UserId
import pe.edu.upc.predictivemaintain.app.iam.fakes.FakeSessionRepository
import pe.edu.upc.predictivemaintain.app.maintenance.domain.entity.WorkOrder
import pe.edu.upc.predictivemaintain.app.maintenance.domain.sync.PendingOperation
import pe.edu.upc.predictivemaintain.app.maintenance.domain.sync.SyncOperationType
import pe.edu.upc.predictivemaintain.app.maintenance.domain.valueobject.AlertId
import pe.edu.upc.predictivemaintain.app.maintenance.domain.valueobject.AlertSeverity
import pe.edu.upc.predictivemaintain.app.maintenance.domain.valueobject.AssetId
import pe.edu.upc.predictivemaintain.app.maintenance.domain.valueobject.TechnicianId
import pe.edu.upc.predictivemaintain.app.maintenance.domain.valueobject.WorkOrderId
import pe.edu.upc.predictivemaintain.app.maintenance.domain.valueobject.WorkOrderStatus
import pe.edu.upc.predictivemaintain.app.maintenance.fakes.FakePendingOperationQueue
import pe.edu.upc.predictivemaintain.app.maintenance.infrastructure.local.MaintenanceDatabase
import pe.edu.upc.predictivemaintain.app.maintenance.infrastructure.local.WorkOrderLocalStore
import pe.edu.upc.predictivemaintain.app.maintenance.infrastructure.remote.AssignWorkOrderRequestDto
import pe.edu.upc.predictivemaintain.app.maintenance.infrastructure.remote.CompleteWorkOrderRequestDto
import pe.edu.upc.predictivemaintain.app.maintenance.infrastructure.remote.CreateWorkOrderRequestDto
import pe.edu.upc.predictivemaintain.app.maintenance.infrastructure.remote.EvidenceDto
import pe.edu.upc.predictivemaintain.app.maintenance.infrastructure.remote.StartWorkOrderRequestDto
import pe.edu.upc.predictivemaintain.app.maintenance.infrastructure.remote.WorkOrderApiService
import pe.edu.upc.predictivemaintain.app.maintenance.infrastructure.remote.WorkOrderDto
import pe.edu.upc.predictivemaintain.app.maintenance.infrastructure.remote.WorkOrderPageDto
import retrofit2.Response
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.time.Instant

/** US-28 offline behavior of the repository: Room fallback for the list and queueing of start / complete. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class WorkOrderRepositoryImplOfflineTest {

    private class FakeApi : WorkOrderApiService {
        var failure: Throwable? = null
        var serverOrders: List<WorkOrderDto> = emptyList()
        var httpError: Int? = null

        override suspend fun getWorkOrders(status: String?, page: Int, size: Int): Response<WorkOrderPageDto> {
            failure?.let { throw it }
            httpError?.let { return Response.error(it, ResponseBody.create(null, "")) }
            val items = serverOrders.filter { status == null || it.status == status }
            return Response.success(WorkOrderPageDto(items, items.size.toLong(), page, size, 1))
        }

        override suspend fun startWorkOrder(id: String, request: StartWorkOrderRequestDto): Response<WorkOrderDto> =
            throw failure ?: IllegalStateException("online start not used")

        override suspend fun completeWorkOrder(id: String, request: CompleteWorkOrderRequestDto): Response<WorkOrderDto> =
            throw failure ?: IllegalStateException("online complete not used")

        override suspend fun createWorkOrder(request: CreateWorkOrderRequestDto): Response<WorkOrderDto> = TODO()
        override suspend fun assignWorkOrder(id: String, request: AssignWorkOrderRequestDto): Response<WorkOrderDto> = TODO()
        override suspend fun uploadAttachment(id: String, file: MultipartBody.Part): Response<Unit> = TODO()
        override suspend fun getAttachments(id: String): Response<List<EvidenceDto>> = TODO()
        override suspend fun downloadAttachment(id: String, attachmentId: String): Response<ResponseBody> = TODO()
        override suspend fun getWorkOrder(id: String): Response<WorkOrderDto> = throw failure ?: TODO()
    }

    private lateinit var db: MaintenanceDatabase
    private lateinit var cache: WorkOrderLocalStore
    private lateinit var api: FakeApi
    private lateinit var queue: FakePendingOperationQueue
    private lateinit var sessions: FakeSessionRepository
    private lateinit var repository: WorkOrderRepositoryImpl

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(context, MaintenanceDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        cache = WorkOrderLocalStore(db.workOrderDao())
        api = FakeApi()
        queue = FakePendingOperationQueue()
        sessions = FakeSessionRepository().also { it.setSessionSync(session(Role.TECHNICIAN)) }
        repository = build(queue)
    }

    @After
    fun tearDown() = db.close()

    private fun build(pendingQueue: pe.edu.upc.predictivemaintain.app.maintenance.domain.sync.PendingOperationQueue) =
        WorkOrderRepositoryImpl(
            ApplicationProvider.getApplicationContext(), api, ErrorParser(), cache, pendingQueue, sessions
        )

    private fun session(role: Role) =
        AuthSession(UserId("u1"), TenantId("t"), listOf(role), AccessToken("tok"), Instant.now().plusSeconds(600))

    private fun dto(id: String, status: String = "ASSIGNED", assignedTo: String? = "u1", openedAt: String = "2026-01-01T10:00:00Z") =
        WorkOrderDto(
            id = id, alertId = "al-$id", assetId = "as-1", assetCode = "PUMP-01", assetName = "Pump",
            severity = "CRITICAL", assignedUserId = assignedTo, status = status, summary = null,
            openedAt = openedAt, completedAt = null, version = 3
        )

    private fun order(id: String, status: WorkOrderStatus = WorkOrderStatus.ASSIGNED) = WorkOrder(
        id = WorkOrderId(id), alertId = AlertId("al-$id"), assetId = AssetId("as-1"), assetCode = "PUMP-01",
        assetName = "Pump", severity = AlertSeverity.CRITICAL, assignedUserId = TechnicianId("u1"),
        status = status, summary = null, openedAt = Instant.parse("2026-01-01T10:00:00Z"),
        completedAt = null, version = 3
    )

    private fun pending(id: String, type: SyncOperationType) = PendingOperation(
        operationId = "op-$id-$type", workOrderId = id, userId = "u1", type = type,
        performedAt = Instant.parse("2026-01-02T10:00:00Z"), summary = if (type == SyncOperationType.COMPLETE) "done" else null
    )

    /** Loads two orders online so that they are cached, then goes offline. */
    private suspend fun cacheTwoOrdersThenGoOffline() {
        api.serverOrders = listOf(dto("wo-1"), dto("wo-2", openedAt = "2026-01-02T10:00:00Z"))
        assertTrue(repository.listWorkOrders(null, 0, 20) is Outcome.Success)
        api.failure = UnknownHostException("airplane mode")
    }

    private fun Outcome<*>.items(): List<WorkOrder> {
        @Suppress("UNCHECKED_CAST")
        val page = (this as Outcome.Success<pe.edu.upc.predictivemaintain.app.core.paging.PageResult<WorkOrder>>).data
        return page.items
    }

    // --- list: Room fallback --------------------------------------------------------------------------------

    @Test
    fun `list falls back to the cached rows when the call fails with a network error`() = runBlocking {
        cacheTwoOrdersThenGoOffline()

        val result = repository.listWorkOrders(null, 0, 20)

        assertEquals(listOf("wo-2", "wo-1"), result.items().map { it.id.value })
    }

    @Test
    fun `list keeps the network error when nothing is cached`() = runBlocking {
        api.failure = UnknownHostException("airplane mode")

        val result = repository.listWorkOrders(null, 0, 20)

        assertTrue(result is Outcome.Failure && result.error is AppError.Network)
    }

    @Test
    fun `a failed refresh leaves the cached rows intact`() = runBlocking {
        cacheTwoOrdersThenGoOffline()
        val before = db.workOrderDao().getAll()

        repository.listWorkOrders(null, 0, 20)
        repository.listWorkOrders(WorkOrderStatus.COMPLETED, 0, 20)
        api.failure = null
        api.httpError = 500
        repository.listWorkOrders(null, 0, 20)

        assertEquals(before, db.workOrderDao().getAll())
    }

    @Test
    fun `a technician only sees their own cached orders offline`() = runBlocking {
        api.serverOrders = listOf(dto("wo-1"), dto("wo-other", assignedTo = "someone-else"))
        repository.listWorkOrders(null, 0, 20)
        api.failure = UnknownHostException("airplane mode")

        assertEquals(listOf("wo-1"), repository.listWorkOrders(null, 0, 20).items().map { it.id.value })
    }

    // --- list: queued operations applied over the cache ---------------------------------------------------

    @Test
    fun `an order with a queued COMPLETE is Completed in the list and under the right chip`() = runBlocking {
        cacheTwoOrdersThenGoOffline()
        queue.enqueue(pending("wo-1", SyncOperationType.COMPLETE))

        val all = repository.listWorkOrders(null, 0, 20).items()
        val assigned = repository.listWorkOrders(WorkOrderStatus.ASSIGNED, 0, 20).items()
        val completed = repository.listWorkOrders(WorkOrderStatus.COMPLETED, 0, 20).items()

        assertEquals(WorkOrderStatus.COMPLETED, all.first { it.id.value == "wo-1" }.status)
        assertEquals(listOf("wo-2"), assigned.map { it.id.value })
        assertEquals(listOf("wo-1"), completed.map { it.id.value })
    }

    @Test
    fun `online, a queued COMPLETE is applied over the stale server state and the cache keeps its row`() = runBlocking {
        api.serverOrders = listOf(dto("wo-1"))
        queue.enqueue(pending("wo-1", SyncOperationType.COMPLETE))

        val all = repository.listWorkOrders(null, 0, 20).items()
        val assigned = repository.listWorkOrders(WorkOrderStatus.ASSIGNED, 0, 20).items()

        assertEquals(WorkOrderStatus.COMPLETED, all.single().status)
        assertTrue(assigned.isEmpty())
        // The server copy is older than the queued action, so it must not reach the cache.
        assertTrue(db.workOrderDao().getAll().isEmpty())
    }

    // --- start / complete: every offline failure ends in the queue ------------------------------------------------

    @Test
    fun `every offline failure of start and complete is queued`() = runBlocking {
        val failures = listOf(
            UnknownHostException("airplane mode"),
            SocketTimeoutException("timeout right after toggling airplane mode"),
            ConnectException("refused"),
            IOException("generic io")
        )
        for (failure in failures) {
            for (type in SyncOperationType.values()) {
                queue.operations.value = emptyList()
                cache.put(order("wo-1"))
                api.failure = failure

                val result = when (type) {
                    SyncOperationType.START -> repository.startWorkOrder(WorkOrderId("wo-1"), 3)
                    SyncOperationType.COMPLETE -> repository.completeWorkOrder(WorkOrderId("wo-1"), "done", 3)
                }

                assertTrue("$type after $failure", result is Outcome.Success)
                assertEquals("$type after $failure", listOf(type), queue.operations.value.map { it.type })
            }
        }
    }

    @Test
    fun `an action is still queued when the order is not in the cache`() = runBlocking {
        api.failure = UnknownHostException("airplane mode")

        val result = repository.completeWorkOrder(WorkOrderId("wo-9"), "done", 3)

        assertEquals(1, queue.operations.value.size)
        val error = (result as Outcome.Failure).error as AppError.Api
        assertEquals("OFFLINE_QUEUED_WITHOUT_LOCAL_COPY", error.code)
    }

    @Test
    fun `an action that cannot be queued says so instead of a plain network error`() = runBlocking {
        cache.put(order("wo-1"))
        api.failure = UnknownHostException("airplane mode")
        val brokenQueue = object : pe.edu.upc.predictivemaintain.app.maintenance.domain.sync.PendingOperationQueue by queue {
            override suspend fun enqueue(operation: PendingOperation) = throw IOException("disk full")
        }

        val result = build(brokenQueue).startWorkOrder(WorkOrderId("wo-1"), 3)
        val withoutSession = run {
            sessions.setSessionSync(null)
            repository.startWorkOrder(WorkOrderId("wo-1"), 3)
        }

        for (r in listOf(result, withoutSession)) {
            val error = (r as Outcome.Failure).error as AppError.Api
            assertEquals("OFFLINE_ACTION_NOT_SAVED", error.code)
        }
        assertTrue(queue.operations.value.isEmpty())
    }

    @Test
    fun `a failure that is not a network error is not queued`() = runBlocking {
        cache.put(order("wo-1"))
        api.failure = IllegalStateException("not an io error")

        val result = repository.startWorkOrder(WorkOrderId("wo-1"), 3)

        assertTrue(result is Outcome.Failure && result.error is AppError.Unknown)
        assertTrue(queue.operations.value.isEmpty())
    }
}
