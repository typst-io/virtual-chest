package dev.entree.vchest.dbms

import dev.entree.vchest.mysql.Tables
import org.jooq.DSLContext
import org.jooq.impl.DSL
import java.sql.Connection

object MySQLQueries : ChestQueries(
    ChestTables(
        player = Tables.PLAYER,
        playerId = Tables.PLAYER.PLAYER_ID,
        playerUuid = Tables.PLAYER.PLAYER_UUID,
        playerName = Tables.PLAYER.PLAYER_NAME,
        chest = Tables.CHEST,
        chestNum = Tables.CHEST.CHEST_NUM,
        chestPlayerId = Tables.CHEST.CHEST_PLAYER_ID,
        chestExpiresAt = Tables.CHEST.CHEST_EXPIRES_AT,
        slot = Tables.SLOT,
        slotSlot = Tables.SLOT.SLOT_SLOT,
        slotChestNum = Tables.SLOT.SLOT_CHEST_NUM,
        slotPlayerId = Tables.SLOT.SLOT_PLAYER_ID,
        slotItemBytes = Tables.SLOT.SLOT_ITEM_BYTES,
    ),
    lockRows = true,
) {
    /** The isolation level can only be changed before the transaction begins. The pool restores it afterwards. */
    override fun <T> consistentTransaction(ctx: DSLContext, body: (DSLContext) -> T): T {
        return ctx.connectionResult<T> { connection ->
            connection.transactionIsolation = Connection.TRANSACTION_REPEATABLE_READ
            DSL.using(ctx.configuration().derive(connection))
                .transactionResult<T> { trx -> body(trx.dsl()) }
        }
    }
}
