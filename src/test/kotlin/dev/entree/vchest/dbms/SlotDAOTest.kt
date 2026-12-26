package dev.entree.vchest.dbms

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Test

class SlotDAOTest {
    @Test
    fun `slots are compared by the contents of their items`() {
        val slot = SlotDAO(0, 1, 1, byteArrayOf(42))
        val same = SlotDAO(0, 1, 1, byteArrayOf(42))
        assertEquals(slot, same)
        assertEquals(slot.hashCode(), same.hashCode())
        assertNotEquals(slot, SlotDAO(0, 1, 1, byteArrayOf(99)))
    }
}
