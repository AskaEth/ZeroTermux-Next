package dev.zerotermux.common

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class KeepTogetherTest {

    @Test
    fun aShortFactIsBoundWhole() {
        assertEquals("Up 42 min", keepTogether("Up 42 min"))
    }

    @Test
    fun aListOfBoundNamesStillWrapsBetweenNames() {
        // "Debian 13" must never split, but the list may wrap after each comma.
        val names = listOf("Native Termux", "Ubuntu 26.04", "Debian 13").map(::keepTogether)
        val fact = keepTogether(names.joinToString(", "))
        assertTrue(fact.contains("Debian 13"))
        assertTrue(fact.contains(", "))
        assertFalse(fact.contains("Debian 13"))
    }

    @Test
    fun aFactWithABoundPluralStaysWhole() {
        // The duration plural arrives as "1 min"; the space after "Up" must be bound too.
        assertEquals("Up 1 min", keepTogether("Up 1 min"))
    }

    @Test
    fun aChineseFactWithABoundPluralIsJoined() {
        val fact = keepTogether("已运行 1 分钟")
        assertFalse(fact.contains(' '))
        assertEquals("已运行 1 分钟", fact.replace("⁠", ""))
        // Every character is joined to the next, so the line can only break around the fact.
        assertEquals(fact.replace("⁠", "").length - 1, fact.count { it == '⁠' })
    }

    @Test
    fun aChineseListWrapsOnlyAfterItsSeparator() {
        val fact = keepTogether("通知、电池优化")
        assertEquals("通⁠知⁠、电⁠池⁠优⁠化", fact)
    }

    @Test
    fun aLongFactMayStillWrapBetweenWords() {
        assertEquals("Last used 3 days ago", keepTogether("Last used 3 days ago"))
    }

    @Test
    fun bindingTwiceChangesNothing() {
        val once = keepTogether("已运行 1 分钟")
        assertEquals(once, keepTogether(once))
        assertEquals(keepTogether("Up 42 min"), keepTogether(keepTogether("Up 42 min")))
    }

}
