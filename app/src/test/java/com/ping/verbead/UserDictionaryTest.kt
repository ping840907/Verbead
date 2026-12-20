package com.ping.verbead

import org.junit.Assert.assertEquals
import org.junit.Test

class UserDictionaryTest {

    @Test
    fun apply_doesNotCascadeReplacements() {
        val entries = mapOf(
            "foo" to "bar",
            "bar" to "baz"
        )
        assertEquals("bar and baz", UserDictionary.apply("foo and bar", entries))
    }

    @Test
    fun apply_swapsKeysCleanlyInSinglePass() {
        val entries = mapOf(
            "A" to "B",
            "B" to "A"
        )
        assertEquals("BA", UserDictionary.apply("AB", entries))
    }

    @Test
    fun apply_prefersLongestMatchFirst() {
        val entries = mapOf(
            "cat" to "dog",
            "caterpillar" to "butterfly"
        )
        assertEquals("butterfly and dog", UserDictionary.apply("caterpillar and cat", entries))
    }

    @Test
    fun apply_escapesRegexMetacharacters() {
        val entries = mapOf(
            "C++" to "Kotlin",
            "a.b" to "x_y"
        )
        assertEquals("Kotlin x_y axb", UserDictionary.apply("C++ a.b axb", entries))
    }
}
