package dev.entree.vchest.dbms

import dev.entree.vchest.sqlite.Tables
import org.jooq.DSLContext

/** Relies on `transaction_mode=IMMEDIATE`, which locks the whole database when a transaction begins. */
object SQLiteQueries : ChestQueries(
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
    lockRows = false,
) {
    override fun <T> consistentTransaction(ctx: DSLContext, body: (DSLContext) -> T): T {
        return ctx.transactionResult<T> { trx -> body(trx.dsl()) }
    }
}
