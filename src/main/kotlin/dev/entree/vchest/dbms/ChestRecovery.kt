package dev.entree.vchest.dbms

import java.time.LocalDateTime
import java.util.*

/** Items kept aside when the lease [recoveryId] expired without being saved or released. */
data class ChestRecovery(
    val recoveryId: UUID,
    val chestNum: Int,
    val slotCount: Int,
    val movedAt: LocalDateTime,
)

enum class RecoveryResult {
    RESTORED,
    NOT_FOUND,
    CHEST_IN_USE,
    CHEST_NOT_EMPTY,
}
