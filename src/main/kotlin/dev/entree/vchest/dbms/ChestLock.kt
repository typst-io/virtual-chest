package dev.entree.vchest.dbms

import org.jooq.DatePart
import org.jooq.Field
import org.jooq.Record
import org.jooq.Table
import org.jooq.impl.DSL
import org.jooq.impl.SQLDataType
import java.time.LocalDateTime
import java.util.*

/** State of a chest row, judged inside the database so that only its clock matters. */
internal enum class LockState {
    /** Saved or released. */
    FREE,

    /** Opened, but neither saved nor renewed in time. */
    EXPIRED,

    /** Opened by a session that is still alive. */
    HELD;

    companion object {
        fun field(expiresAt: Field<LocalDateTime>): Field<Int> {
            return DSL.case_()
                .`when`(expiresAt.isNull, DSL.inline(FREE.ordinal))
                .`when`(expiresAt.lessOrEqual(DSL.currentLocalDateTime()), DSL.inline(EXPIRED.ordinal))
                .otherwise(DSL.inline(HELD.ordinal))
        }
    }
}

internal class ChestLock(state: Int, private val leaseId: String?) {
    val state: LockState = LockState.values()[state]

    /** The contents were handed out under a lease and never saved, so they must not be returned again. */
    val isWithdrawn: Boolean
        get() = state == LockState.EXPIRED && leaseId != null

    /** The lease that currently owns, or last owned, the chest. */
    val lastLeaseId: String?
        get() = leaseId

    fun isOwnedBy(leaseId: UUID): Boolean = this.leaseId == leaseId.toString()

    companion object {
        /** Added by V3, which the generated jOOQ sources do not include. */
        val LEASE_ID: Field<String> = DSL.field(DSL.name("chest_lease_id"), SQLDataType.CHAR(36))

        /** When a lease taken or renewed now expires, by the clock of the database. */
        fun expiresAfter(leaseSeconds: Int): Field<LocalDateTime> {
            return DSL.localDateTimeAdd(DSL.currentLocalDateTime(), leaseSeconds, DatePart.SECOND)
        }
    }
}

/** The `chest_recovery` table added by V4, which the generated jOOQ sources do not include. */
internal object RecoveryTable {
    val TABLE: Table<Record> = DSL.table(DSL.name("chest_recovery"))
    val ID: Field<String> = DSL.field(DSL.name("recovery_id"), SQLDataType.CHAR(36))
    val SLOT: Field<Int> = DSL.field(DSL.name("recovery_slot"), SQLDataType.INTEGER)
    val PLAYER_UUID: Field<String> = DSL.field(DSL.name("recovery_player_uuid"), SQLDataType.VARCHAR(36))
    val CHEST_NUM: Field<Int> = DSL.field(DSL.name("recovery_chest_num"), SQLDataType.INTEGER)
    val ITEM_BYTES: Field<ByteArray> = DSL.field(DSL.name("recovery_item_bytes"), SQLDataType.BLOB)
    val MOVED_AT: Field<LocalDateTime> = DSL.field(DSL.name("recovery_moved_at"), SQLDataType.LOCALDATETIME)
}
