package dev.livermorium

class ChunkBudgetTest {
    @org.junit.Test
    fun limitsElapsedTimeAndResetsBetweenExtractions() {
        val budget = ChunkBudget()
        check(budget.admit(100))
        check(budget.admit(200))
        check(budget.admit(500_099))
        check(!budget.admit(500_100))
        budget.reset()
        check(budget.admit(900_000))
        check(budget.admit(2_000_000))
        check(!budget.admit(2_000_001))
    }

    @org.junit.Test
    fun capsBurstsEvenIfCopiesAreCheap() {
        val budget = ChunkBudget()
        repeat(32) { check(budget.admit(0)) }
        check(!budget.admit(0))
    }
}
