package com.apollographql.cache.normalized.internal

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * [DependentKeys] holds a read's field keys without concatenating them with their record's key, and
 * matches the `recordKey.fieldKey` strings the cache reports its changes with by splitting them. A key
 * it fails to match is a watcher that never refreshes, and one it matches wrongly is a refetch for
 * nothing, so these tests pin it to what testing membership in the concatenated set would answer.
 */
class DependentKeysTest {
  private fun dependentKeys(vararg keys: Pair<String, String>): DependentKeys {
    val dependentKeys = DependentKeys()
    for ((recordKey, fieldKey) in keys) {
      dependentKeys.record(recordKey).fieldKeys.add(fieldKey)
    }
    return dependentKeys
  }

  /**
   * Asserts that [DependentKeys.intersects] answers what an intersection with the concatenated keys
   * would, for [changedKeys] alone and padded with enough unrelated keys to be matched from the other
   * side.
   */
  private fun DependentKeys.assertIntersects(expected: Boolean, vararg changedKeys: String) {
    val concatenated = toSet()
    assertEquals(expected, changedKeys.any { it in concatenated }, "The expectation disagrees with the concatenated keys")
    assertEquals(expected, intersects(changedKeys.toSet()))
    val padded = changedKeys.toSet() + List(concatenated.size + 1) { "Unrelated:$it.field" }
    assertEquals(expected, intersects(padded))
  }

  @Test
  fun matchesAFieldKeyOfItsRecord() {
    val keys = dependentKeys("User:1" to "name", "User:1" to "email", "User:2" to "name")
    keys.assertIntersects(true, "User:1.name")
    keys.assertIntersects(true, "User:1.email")
    keys.assertIntersects(true, "User:2.name")
    keys.assertIntersects(true, "Other:1.name", "User:2.name")
  }

  @Test
  fun doesNotMatchTheFieldKeyOfAnotherRecord() {
    val keys = dependentKeys("User:1" to "name", "User:2" to "email")
    keys.assertIntersects(false, "User:2.name")
    keys.assertIntersects(false, "User:1.email")
    keys.assertIntersects(false, "User:3.name")
  }

  @Test
  fun doesNotMatchAPrefixOrAnExtension() {
    val keys = dependentKeys("User:1" to "name")
    keys.assertIntersects(false, "User:1.nam")
    keys.assertIntersects(false, "User:1.names")
    keys.assertIntersects(false, "User:1")
    keys.assertIntersects(false, "User:1.")
    keys.assertIntersects(false, "User:10.name")
    keys.assertIntersects(false, "ser:1.name")
    keys.assertIntersects(false, "")
  }

  /**
   * Records without a cache key are keyed by their path, which has dots of its own, and arguments are
   * encoded as JSON that can hold dots too, so every dot of a changed key is a candidate separator.
   */
  @Test
  fun matchesKeysHoldingDots() {
    val keys = dependentKeys(
        "users.0" to "name",
        "QUERY_ROOT" to "user({\"email\":\"a.b@c.d\"})",
        "User:a.b" to "avatar({\"size\":1.5})",
    )
    keys.assertIntersects(true, "users.0.name")
    keys.assertIntersects(true, "QUERY_ROOT.user({\"email\":\"a.b@c.d\"})")
    keys.assertIntersects(true, "User:a.b.avatar({\"size\":1.5})")

    keys.assertIntersects(false, "users.1.name")
    keys.assertIntersects(false, "users.0.name.first")
    keys.assertIntersects(false, "QUERY_ROOT.user({\"email\":\"a.b@c.e\"})")
    keys.assertIntersects(false, "User:a.avatar({\"size\":1.5})")
  }

  /**
   * One record key is a prefix of the other, with the field keys arranged so that splitting a changed
   * key at the first dot that finds a record would match the wrong one.
   */
  @Test
  fun triesEverySeparator() {
    val keys = dependentKeys("a" to "x", "a.b" to "c")
    keys.assertIntersects(true, "a.b.c")
    keys.assertIntersects(true, "a.x")
    keys.assertIntersects(false, "a.b.x")
    keys.assertIntersects(false, "a.c")
  }

  @Test
  fun isEmptyWhenNothingWasRead() {
    val keys = DependentKeys()
    keys.assertIntersects(false, "User:1.name")
    assertTrue(keys.toSet().isEmpty())
  }

  @Test
  fun aRecordReadAgainWithTheSameFieldsIsNotAddedTwice() {
    val keys = DependentKeys()
    val fields = listOf("name")
    val otherFields = listOf("name")

    val record = keys.record("User:1")
    assertTrue(keys.isNewRead(record, fields))
    assertFalse(keys.isNewRead(keys.record("User:1"), fields))
    // Equal but not the same: the reader only reuses the instances it collected itself.
    assertTrue(keys.isNewRead(record, otherFields))
  }
}
