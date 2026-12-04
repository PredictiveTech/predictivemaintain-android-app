package pe.edu.upc.predictivemaintain.app.maintenance.infrastructure.implementation

import android.content.Context
import android.net.Uri
import android.webkit.MimeTypeMap
import dagger.hilt.android.qualifiers.ApplicationContext
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.MultipartBody
import okhttp3.RequestBody.Companion.toRequestBody
import pe.edu.upc.predictivemaintain.app.core.error.AppError
import pe.edu.upc.predictivemaintain.app.core.error.Outcome
import pe.edu.upc.predictivemaintain.app.core.network.ErrorParser
import pe.edu.upc.predictivemaintain.app.core.network.safeApiCall
import pe.edu.upc.predictivemaintain.app.core.paging.PageResult
import pe.edu.upc.predictivemaintain.app.maintenance.domain.entity.Evidence
import pe.edu.upc.predictivemaintain.app.maintenance.domain.entity.WorkOrder
import pe.edu.upc.predictivemaintain.app.iam.domain.repository.SessionRepository
import pe.edu.upc.predictivemaintain.app.maintenance.domain.repository.WorkOrderRepository
import pe.edu.upc.predictivemaintain.app.maintenance.domain.sync.PendingOperation
import pe.edu.upc.predictivemaintain.app.maintenance.domain.sync.PendingOperationQueue
import pe.edu.upc.predictivemaintain.app.maintenance.domain.sync.SyncOperationType
import pe.edu.upc.predictivemaintain.app.maintenance.infrastructure.local.WorkOrderLocalStore
import pe.edu.upc.predictivemaintain.app.maintenance.domain.valueobject.AlertId
import pe.edu.upc.predictivemaintain.app.maintenance.domain.valueobject.TechnicianId
import pe.edu.upc.predictivemaintain.app.maintenance.domain.valueobject.WorkOrderId
import pe.edu.upc.predictivemaintain.app.maintenance.domain.valueobject.WorkOrderStatus
import pe.edu.upc.predictivemaintain.app.maintenance.infrastructure.mapper.EvidenceMapper
import pe.edu.upc.predictivemaintain.app.maintenance.infrastructure.mapper.WorkOrderMapper
import pe.edu.upc.predictivemaintain.app.maintenance.infrastructure.remote.AssignWorkOrderRequestDto
import pe.edu.upc.predictivemaintain.app.maintenance.infrastructure.remote.CompleteWorkOrderRequestDto
import pe.edu.upc.predictivemaintain.app.maintenance.infrastructure.remote.CreateWorkOrderRequestDto
import pe.edu.upc.predictivemaintain.app.maintenance.infrastructure.remote.StartWorkOrderRequestDto
import pe.edu.upc.predictivemaintain.app.maintenance.infrastructure.remote.WorkOrderApiService
import pe.edu.upc.predictivemaintain.app.iam.domain.valueobject.Role
import pe.edu.upc.predictivemaintain.app.maintenance.domain.sync.PendingOperationOverlay
import java.time.Instant
import java.util.UUID
import kotlin.coroutines.cancellation.CancellationException
import javax.inject.Inject

class WorkOrderRepositoryImpl @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val apiService: WorkOrderApiService,
    private val errorParser: ErrorParser,
    private val cache: WorkOrderLocalStore,
    private val pendingQueue: PendingOperationQueue,
    private val sessionRepository: SessionRepository
) : WorkOrderRepository {

    override suspend fun listWorkOrders(
        status: WorkOrderStatus?,
        page: Int,
        size: Int
    ): Outcome<PageResult<WorkOrder>> {
        val statusQuery = WorkOrderMapper.statusToApiQuery(status)
        val pending = pendingQueue.list()
        return when (val apiResult = safeApiCall(errorParser) {
            apiService.getWorkOrders(status = statusQuery, page = page, size = size)
        }) {
            is Outcome.Success -> when (val mapped = WorkOrderMapper.toDomain(apiResult.data)) {
                is Outcome.Success -> Outcome.Success(fromServer(mapped.data, pending, status))
                is Outcome.Failure -> mapped
            }
            is Outcome.Failure ->
                if (apiResult.error is AppError.Network) fromCache(pending, status, page, size) ?: apiResult
                else apiResult
        }
    }

    /**
     * Caches the page and shows it with the queued actions applied. Rows that have a queued action keep their
     * local state: the server has not seen the action yet, so its copy is older than ours.
     */
    private suspend fun fromServer(
        page: PageResult<WorkOrder>,
        pending: List<PendingOperation>,
        status: WorkOrderStatus?
    ): PageResult<WorkOrder> {
        val pendingIds = pending.map { it.workOrderId }.toSet()
        cache.putAll(page.items.filter { it.id.value !in pendingIds })
        val items = PendingOperationOverlay.applyAll(page.items, pending)
            .filter { status == null || it.status == status }
        val extra = if (page.page == 0 && status != null && pendingIds.isNotEmpty()) {
            // Orders whose queued action moved them into this filter while the server still lists them elsewhere.
            val listed = items.map { it.id.value }.toSet()
            PendingOperationOverlay.applyAll(cache.getAll().filter { it.id.value in pendingIds }, pending)
                .filter { it.status == status && it.id.value !in listed }
        } else emptyList()
        return page.copy(items = items + extra)
    }

    /**
     * Offline: the list is the Room copy of the technician's orders with the queued actions applied. Only reads
     * the cache, so a failed refresh never changes it. Returns null when nothing is cached, so the caller keeps
     * the network error instead of showing an empty list.
     */
    private suspend fun fromCache(
        pending: List<PendingOperation>,
        status: WorkOrderStatus?,
        page: Int,
        size: Int
    ): Outcome<PageResult<WorkOrder>>? {
        val session = sessionRepository.currentSession()
        val onlyOwn = session != null &&
            Role.TECHNICIAN in session.roles && Role.MAINTENANCE_MANAGER !in session.roles
        val visible = cache.getAll().filter { !onlyOwn || it.assignedUserId?.value == session?.userId?.value }
        if (visible.isEmpty()) return null

        val matching = PendingOperationOverlay.applyAll(visible, pending)
            .filter { status == null || it.status == status }
        val pageSize = size.coerceAtLeast(1)
        return Outcome.Success(
            PageResult(
                items = matching.drop(page * pageSize).take(pageSize),
                page = page,
                totalPages = (matching.size + pageSize - 1) / pageSize,
                totalElements = matching.size.toLong()
            )
        )
    }

    override suspend fun getWorkOrder(id: WorkOrderId): Outcome<WorkOrder> {
        return when (val apiResult = safeApiCall(errorParser) {
            apiService.getWorkOrder(id.value)
        }) {
            is Outcome.Success -> cached(WorkOrderMapper.toDomain(apiResult.data))
            is Outcome.Failure -> {
                val local = if (apiResult.error is AppError.Network) cache.get(id.value) else null
                if (local != null) Outcome.Success(local) else apiResult
            }
        }
    }

    override suspend fun createWorkOrder(alertId: AlertId): Outcome<WorkOrder> {
        val request = CreateWorkOrderRequestDto(alertId = alertId.value)
        return when (val apiResult = safeApiCall(errorParser) {
            apiService.createWorkOrder(request)
        }) {
            is Outcome.Success -> cached(WorkOrderMapper.toDomain(apiResult.data))
            is Outcome.Failure -> apiResult
        }
    }

    override suspend fun assignWorkOrder(
        id: WorkOrderId,
        technicianId: TechnicianId,
        expectedVersion: Long
    ): Outcome<WorkOrder> {
        val request = AssignWorkOrderRequestDto(
            technicianId = technicianId.value,
            expectedVersion = expectedVersion
        )
        return when (val apiResult = safeApiCall(errorParser) {
            apiService.assignWorkOrder(id.value, request)
        }) {
            is Outcome.Success -> cached(WorkOrderMapper.toDomain(apiResult.data))
            is Outcome.Failure -> apiResult
        }
    }

    override suspend fun startWorkOrder(
        id: WorkOrderId,
        expectedVersion: Long
    ): Outcome<WorkOrder> {
        val request = StartWorkOrderRequestDto(expectedVersion = expectedVersion)
        return when (val apiResult = safeApiCall(errorParser) {
            apiService.startWorkOrder(id.value, request)
        }) {
            is Outcome.Success -> cached(WorkOrderMapper.toDomain(apiResult.data))
            is Outcome.Failure -> queueIfOffline(apiResult, id, SyncOperationType.START, null)
        }
    }

    override suspend fun completeWorkOrder(
        id: WorkOrderId,
        summary: String,
        expectedVersion: Long
    ): Outcome<WorkOrder> {
        val request = CompleteWorkOrderRequestDto(
            status = "COMPLETED",
            summary = summary,
            expectedVersion = expectedVersion
        )
        return when (val apiResult = safeApiCall(errorParser) {
            apiService.completeWorkOrder(id.value, request)
        }) {
            is Outcome.Success -> cached(WorkOrderMapper.toDomain(apiResult.data))
            is Outcome.Failure -> queueIfOffline(apiResult, id, SyncOperationType.COMPLETE, summary)
        }
    }

    private suspend fun cached(result: Outcome<WorkOrder>): Outcome<WorkOrder> {
        if (result is Outcome.Success) cache.put(result.data)
        return result
    }

    /**
     * US-28. When the call failed because there is no connection, the action is stored in the queue to be
     * sent later and the order is returned with its optimistic state. Any other failure is returned as is.
     */
    private suspend fun queueIfOffline(
        failure: Outcome.Failure,
        id: WorkOrderId,
        type: SyncOperationType,
        summary: String?
    ): Outcome<WorkOrder> {
        if (failure.error !is AppError.Network) return failure
        val userId = sessionRepository.currentSession()?.userId?.value ?: return notSaved()

        val operation = PendingOperation(
            operationId = UUID.randomUUID().toString(),
            workOrderId = id.value,
            userId = userId,
            type = type,
            performedAt = Instant.now(),
            summary = summary
        )
        try {
            pendingQueue.enqueue(operation)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return notSaved()
        }

        // The action is in the queue from here on. The cached copy only serves to show the optimistic state,
        // so a missing or unreadable row no longer loses the action.
        val current = try {
            cache.get(id.value)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        } ?: return Outcome.Failure(
            AppError.Api(
                httpStatus = 0,
                code = QUEUED_WITHOUT_LOCAL_COPY,
                detail = "No connection. The action was saved and will be sent when you are back online."
            )
        )
        val optimistic = PendingOperationOverlay.apply(current, listOf(operation))
        try {
            cache.put(optimistic)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // The queue is what matters; the optimistic state is still returned.
        }
        return Outcome.Success(optimistic)
    }

    private fun notSaved(): Outcome.Failure = Outcome.Failure(
        AppError.Api(
            httpStatus = 0,
            code = OFFLINE_ACTION_NOT_SAVED,
            detail = "No connection, and the action could not be saved on this device. Please try again."
        )
    )

    private companion object {
        const val OFFLINE_ACTION_NOT_SAVED = "OFFLINE_ACTION_NOT_SAVED"
        const val QUEUED_WITHOUT_LOCAL_COPY = "OFFLINE_QUEUED_WITHOUT_LOCAL_COPY"
    }

    override suspend fun uploadAttachment(
        id: WorkOrderId,
        imageUriString: String
    ): Outcome<Unit> {
        return try {
            val uri = Uri.parse(imageUriString)
            val mimeType = context.contentResolver.getType(uri)
                ?.takeIf { it.startsWith("image/") }
                ?: return Outcome.Failure(AppError.InvalidResponse("mimeType"))
            val mediaType = mimeType.toMediaTypeOrNull()
                ?: return Outcome.Failure(AppError.InvalidResponse("mimeType"))
            val bytes = context.contentResolver.openInputStream(uri)?.use { inputStream ->
                inputStream.readBytes()
            } ?: return Outcome.Failure(AppError.InvalidResponse("Invalid image URI"))

            val extension = MimeTypeMap.getSingleton().getExtensionFromMimeType(mimeType) ?: "jpg"
            val requestBody = bytes.toRequestBody(mediaType)
            val part = MultipartBody.Part.createFormData("file", "attachment.$extension", requestBody)

            when (val result = safeApiCall(errorParser) {
                apiService.uploadAttachment(id.value, part)
            }) {
                is Outcome.Success -> Outcome.Success(Unit)
                is Outcome.Failure -> result
            }
        } catch (e: Exception) {
            Outcome.Failure(AppError.Unknown(e))
        }
    }

    override suspend fun listAttachments(id: WorkOrderId): Outcome<List<Evidence>> {
        return when (val result = safeApiCall(errorParser) { apiService.getAttachments(id.value) }) {
            is Outcome.Success -> EvidenceMapper.toDomain(result.data)
            is Outcome.Failure -> result
        }
    }
}
