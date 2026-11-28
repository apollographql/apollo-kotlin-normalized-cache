package test

import com.apollographql.cache.normalized.api.NormalizedCacheFactory
import com.apollographql.cache.normalized.memory.MemoryCacheFactory
import com.apollographql.cache.normalized.testing.SqlNormalizedCacheFactory

/**
 * [EmbeddedFieldsTest] with the records serialized to SQLite and back.
 */
class EmbeddedFieldsSqlTest : EmbeddedFieldsTest() {
  override fun normalizedCacheFactory(): NormalizedCacheFactory = SqlNormalizedCacheFactory()
}

/**
 * [EmbeddedFieldsTest] with a memory cache in front of SQLite.
 */
class EmbeddedFieldsChainedTest : EmbeddedFieldsTest() {
  override fun normalizedCacheFactory(): NormalizedCacheFactory = MemoryCacheFactory().chain(SqlNormalizedCacheFactory())
}
