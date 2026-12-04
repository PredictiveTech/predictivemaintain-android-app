package pe.edu.upc.predictivemaintain.app.maintenance.domain.sync

import pe.edu.upc.predictivemaintain.app.maintenance.domain.entity.WorkOrder
import pe.edu.upc.predictivemaintain.app.maintenance.domain.valueobject.WorkOrderStatus

/**
 * US-28. The state an order has for the technician once the actions still waiting to sync are applied on top
 * of what was last seen from the server (the "effective" state). Lists and filters use it, so an order with a
 * queued COMPLETE is Completed and not Assigned.
 */
object PendingOperationOverlay {

    fun apply(order: WorkOrder, operations: List<PendingOperation>): WorkOrder =
        operations.filter { it.workOrderId == order.id.value }.fold(order) { current, op ->
            when (op.type) {
                SyncOperationType.START -> current.copy(status = WorkOrderStatus.IN_PROGRESS)
                SyncOperationType.COMPLETE -> current.copy(
                    status = WorkOrderStatus.COMPLETED,
                    summary = op.summary,
                    completedAt = op.performedAt
                )
            }
        }

    fun applyAll(orders: List<WorkOrder>, operations: List<PendingOperation>): List<WorkOrder> =
        if (operations.isEmpty()) orders else orders.map { apply(it, operations) }
}
