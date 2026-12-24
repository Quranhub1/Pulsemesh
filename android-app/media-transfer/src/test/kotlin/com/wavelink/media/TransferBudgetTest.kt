package com.wavelink.media

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TransferBudgetTest {
    @Test
    fun enforcesConcurrencyAndByteLimits() {
        val budget = TransferBudget(maxConcurrentTransfers = 2, maxTotalBytes = 1_000)

        assertTrue(budget.acquire("a", 600))
        assertTrue(budget.acquire("b", 400))
        assertEquals(TransferBudgetSnapshot(2, 1_000), budget.snapshot())

        assertFalse(budget.acquire("c", 1))
        assertFalse(budget.acquire("d", 1))

        budget.release("a")
        assertTrue(budget.acquire("c", 500))
        assertEquals(TransferBudgetSnapshot(2, 900), budget.snapshot())
    }

    @Test
    fun releaseIsIdempotentAndAllowsFullReuse() {
        val budget = TransferBudget(maxConcurrentTransfers = 1, maxTotalBytes = 100)
        assertTrue(budget.acquire("a", 100))
        assertFalse(budget.acquire("b", 1))

        budget.release("a")
        budget.release("a")
        assertTrue(budget.acquire("b", 100))
        assertEquals(TransferBudgetSnapshot(1, 100), budget.snapshot())
    }
}