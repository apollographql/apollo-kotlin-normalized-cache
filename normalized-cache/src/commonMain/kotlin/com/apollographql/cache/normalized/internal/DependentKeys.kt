package com.apollographql.cache.normalized.internal

import com.apollographql.apollo.api.ExecutionContext

/**
 * Cache header asking a read to report the field keys it read, as
 * [CacheBatchReaderData.dependentKeys] and then as a [DependentKeysContext] on the response.
 *
 * Only watchers have a use for them, and collecting them costs a key per field read, so a read that
 * did not ask for them does not pay for them.
 */
internal const val COLLECT_DEPENDENT_KEYS = "collect-dependent-keys"

/**
 * The field keys a response was read from.
 *
 * Only present on responses served by a cache read made with [COLLECT_DEPENDENT_KEYS] set to true.
 */
internal class DependentKeysContext(val dependentKeys: DependentKeys) : ExecutionContext.Element {
  override val key: ExecutionContext.Key<*>
    get() = Key

  companion object Key : ExecutionContext.Key<DependentKeysContext>
}

/**
 * The field keys a read depends on, grouped by the key of the record they were read from.
 *
 * The cache reports its changes as `recordKey.fieldKey` strings. Building one of those for every field
 * read costs a string per field each time a watcher refetches, for a set whose only use is to be tested
 * against the next change. The two parts are kept apart instead, as the strings the read already holds,
 * and a changed key is matched by looking up each of its prefixes ending at a dot, without allocating.
 *
 * Built by a single read, and only read once that read has handed it over.
 */
internal class DependentKeys {
  private val records = HashMap<RecordKey, Record>()

  /**
   * The number of field keys held, counted the first time it is needed: only once the read is done
   * adding them.
   */
  private var size = -1

  /**
   * The field keys read from one record.
   */
  internal class Record {
    internal val fieldKeys = ArrayList<String>()

    /**
     * The fields the record was last read with. The objects of a list often reference the same
     * record, and read it with the same fields every time: its keys are only added the first time.
     */
    internal var lastFields: List<*>? = null
  }

  fun record(recordKey: String): Record {
    return records.getOrPut(RecordKey(recordKey, recordKey.length, hash(recordKey, recordKey.length))) { Record() }
  }

  /**
   * Whether the keys of [fields] are still to be added to [record], which is the case unless it was
   * last read with these same [fields].
   */
  fun isNewRead(record: Record, fields: List<*>): Boolean {
    if (record.lastFields === fields) return false
    record.lastFields = fields
    return true
  }

  /**
   * Whether one of [keys] is the key of a field held here, that is `recordKey.fieldKey`.
   */
  fun intersects(keys: Set<String>): Boolean {
    if (size < 0) {
      size = records.values.sumOf { it.fieldKeys.size }
    }
    if (size < keys.size) {
      // Fewer keys here than changed ones: look these up rather than scan all of those.
      for ((recordKey, record) in records) {
        for (fieldKey in record.fieldKeys) {
          if ("${recordKey.string}.$fieldKey" in keys) return true
        }
      }
      return false
    }
    val probe = RecordKey("", 0, 0)
    for (key in keys) {
      if (contains(key, probe)) return true
    }
    return false
  }

  /**
   * Whether [key] is `recordKey.fieldKey` for one of the field keys held here.
   *
   * Record keys and field keys can both contain dots, so every dot of [key] is tried as the separator.
   */
  private fun contains(key: String, probe: RecordKey): Boolean {
    var hash = 0
    for (i in key.indices) {
      val c = key[i]
      if (c == '.') {
        probe.string = key
        probe.length = i
        probe.hash = hash
        val record = records[probe]
        if (record != null) {
          val fieldKeyLength = key.length - i - 1
          for (fieldKey in record.fieldKeys) {
            if (fieldKey.length == fieldKeyLength && key.regionMatches(i + 1, fieldKey, 0, fieldKeyLength)) {
              return true
            }
          }
        }
      }
      hash = 31 * hash + c.code
    }
    return false
  }

  /**
   * The field keys held here, spelled the way the cache reports its changes.
   */
  fun toSet(): Set<String> {
    val set = HashSet<String>()
    for ((recordKey, record) in records) {
      for (fieldKey in record.fieldKeys) {
        set.add("${recordKey.string}.$fieldKey")
      }
    }
    return set
  }

  /**
   * The first [length] characters of [string], so that a changed key can look a record up by one of
   * its own prefixes. The instances held by [records] never change; only the probe [contains] looks
   * them up with does.
   */
  private class RecordKey(var string: String, var length: Int, var hash: Int) {
    override fun hashCode(): Int = hash

    override fun equals(other: Any?): Boolean {
      if (other !is RecordKey) return false
      return hash == other.hash && length == other.length && string.regionMatches(0, other.string, 0, length)
    }
  }

  private companion object {
    /**
     * The hash of the first [length] characters of [string], as [contains] computes it while scanning a
     * key.
     */
    fun hash(string: String, length: Int): Int {
      var hash = 0
      for (i in 0 until length) {
        hash = 31 * hash + string[i].code
      }
      return hash
    }
  }
}
