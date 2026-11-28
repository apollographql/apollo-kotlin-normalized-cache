package test

import cache.include.UsersWithAvatarsQuery
import cache.include.UsersWithCompaniesQuery
import cache.include.UsersWithEmbeddedCompaniesQuery
import com.apollographql.apollo.api.Executable
import com.apollographql.cache.normalized.CacheManager
import com.apollographql.cache.normalized.api.ApolloCacheHeaders
import com.apollographql.cache.normalized.api.CacheControlCacheResolver
import com.apollographql.cache.normalized.api.CacheHeaders
import com.apollographql.cache.normalized.api.CacheKey
import com.apollographql.cache.normalized.api.CacheKeyGenerator
import com.apollographql.cache.normalized.api.CacheKeyGeneratorContext
import com.apollographql.cache.normalized.api.CacheResolver
import com.apollographql.cache.normalized.api.DefaultCacheResolver
import com.apollographql.cache.normalized.api.DefaultFieldKeyGenerator
import com.apollographql.cache.normalized.api.EmbeddedFieldsContext
import com.apollographql.cache.normalized.api.EmbeddedFieldsProvider
import com.apollographql.cache.normalized.api.EmptyEmbeddedFieldsProvider
import com.apollographql.cache.normalized.api.FieldKeyContext
import com.apollographql.cache.normalized.api.FieldKeyGenerator
import com.apollographql.cache.normalized.api.GlobalMaxAgeProvider
import com.apollographql.cache.normalized.api.ResolverContext
import com.apollographql.cache.normalized.memory.MemoryCacheFactory
import com.apollographql.cache.normalized.testing.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration

/**
 * The reader memoizes field keys per (parent type, field) and hands the resolver a [FieldKeyGenerator]
 * answering from that memo, so a field's arguments are encoded once per read rather than once per
 * object, or twice with [CacheControlCacheResolver]. These tests pin down that the memo does not change
 * what is read: values of fields with arguments, objects embedded in their parent, and keys a resolver
 * asks for with other variables than the read's.
 */
class ReaderFieldKeysTest {
  private class RecordingFieldKeyGenerator : FieldKeyGenerator {
    val calls = mutableListOf<Pair<String, String>>()

    override fun getFieldKey(context: FieldKeyContext): String {
      calls.add(context.parentType to context.field.responseName)
      return DefaultFieldKeyGenerator.getFieldKey(context)
    }

    fun drain(): List<Pair<String, String>> = calls.toList().also { calls.clear() }
  }

  private object TypenameAndIdKeys : CacheKeyGenerator {
    override fun cacheKeyForObject(obj: Map<String, Any?>, context: CacheKeyGeneratorContext): CacheKey? {
      val typename = obj["__typename"] as? String ?: return null
      val id = obj["id"] as? String ?: return null
      return CacheKey(typename, id)
    }
  }

  private object CompanyIsEmbedded : EmbeddedFieldsProvider {
    override fun isEmbedded(context: EmbeddedFieldsContext) = context.field.name == "company"
  }

  private fun cacheManager(
      fieldKeyGenerator: FieldKeyGenerator = DefaultFieldKeyGenerator,
      cacheResolver: CacheResolver = DefaultCacheResolver,
      embeddedFieldsProvider: EmbeddedFieldsProvider = EmptyEmbeddedFieldsProvider,
  ) = CacheManager(
      normalizedCacheFactory = MemoryCacheFactory(),
      cacheKeyGenerator = TypenameAndIdKeys,
      cacheResolver = cacheResolver,
      fieldKeyGenerator = fieldKeyGenerator,
      embeddedFieldsProvider = embeddedFieldsProvider,
  )

  private val receivedNow = CacheHeaders.Builder().addHeader(ApolloCacheHeaders.RECEIVED_DATE, "1").build()
  private val readNow = CacheHeaders.Builder().addHeader(ApolloCacheHeaders.CURRENT_DATE, "2").build()

  private fun users(count: Int) = List(count) { index ->
    UsersWithAvatarsQuery.User(id = index.toString(), avatar = "avatar$index")
  }

  private suspend fun fieldKeysAskedForReading(count: Int, cacheResolver: CacheResolver): List<Pair<String, String>> {
    val generator = RecordingFieldKeyGenerator()
    val cacheManager = cacheManager(generator, cacheResolver)
    val operation = UsersWithAvatarsQuery(size = 64)
    cacheManager.writeOperation(operation, UsersWithAvatarsQuery.Data(users = users(count)), cacheHeaders = receivedNow)
    generator.drain()

    val data = cacheManager.readOperation(operation, cacheHeaders = readNow).data!!
    assertEquals(List(count) { "avatar$it" }, data.users.map { it.avatar })
    return generator.drain()
  }

  @Test
  fun fieldKeysAreGeneratedOncePerFieldWhenReading() = runTest {
    val oneUser = fieldKeysAskedForReading(1, DefaultCacheResolver)
    val manyUsers = fieldKeysAskedForReading(10, DefaultCacheResolver)

    assertEquals(listOf("Query" to "users", "User" to "id", "User" to "avatar"), oneUser)
    assertEquals(oneUser, manyUsers, "Field keys were generated per object read")
  }

  /**
   * [CacheControlCacheResolver] asks for the key of the field it resolves after its delegate has, so
   * it is the resolver that asks the most.
   */
  @Test
  fun fieldKeysAreGeneratedOncePerFieldWhenReadingWithCacheControl() = runTest {
    val cacheControl = CacheControlCacheResolver(GlobalMaxAgeProvider(Duration.INFINITE), DefaultCacheResolver)
    val oneUser = fieldKeysAskedForReading(1, cacheControl)
    val manyUsers = fieldKeysAskedForReading(10, cacheControl)

    assertEquals(listOf("Query" to "users", "User" to "id", "User" to "avatar"), oneUser)
    assertEquals(oneUser, manyUsers, "Field keys were generated per object read")
  }

  @Test
  fun fieldsWithArgumentsAreReadForEachObject() = runTest {
    val cacheManager = cacheManager()
    val operation = UsersWithCompaniesQuery(size = 64)
    val data = UsersWithCompaniesQuery.Data(
        users = List(3) { index ->
          UsersWithCompaniesQuery.User(
              __typename = "User",
              id = "$index",
              name = "name$index",
              avatar = "avatar$index",
              company = UsersWithCompaniesQuery.Company(__typename = "Company", id = "${index % 2}", name = "company${index % 2}", logo = "logo${index % 2}"),
          )
        },
    )
    cacheManager.writeOperation(operation, data)

    assertEquals(data, cacheManager.readOperation(operation).data)
    // Another value of the argument is another field
    assertEquals(null, cacheManager.readOperation(UsersWithCompaniesQuery(size = 128)).data)
  }

  /**
   * An embedded object is stored in its parent's record and resolved again on its own to find the
   * references it holds.
   */
  @Test
  fun embeddedObjectsAreReadWithTheirParent() = runTest {
    val cacheManager = cacheManager(embeddedFieldsProvider = CompanyIsEmbedded)
    val operation = UsersWithEmbeddedCompaniesQuery(size = 64)
    val data = UsersWithEmbeddedCompaniesQuery.Data(
        users = List(3) { index ->
          UsersWithEmbeddedCompaniesQuery.User(
              __typename = "User",
              id = "$index",
              name = "name$index",
              avatar = "avatar$index",
              company = UsersWithEmbeddedCompaniesQuery.Company(__typename = "Company", id = "c$index", name = "company$index"),
          )
        },
    )
    cacheManager.writeOperation(operation, data)

    val company = cacheManager.accessCache { it.loadRecord(CacheKey("Company", "c0"), CacheHeaders.NONE) }
    assertEquals(null, company, "The company was not embedded")
    assertEquals(data, cacheManager.readOperation(operation).data)
  }

  /**
   * A resolver can ask the [FieldKeyGenerator] it is handed for a key with other variables than the
   * read's. That key is not the memoized one.
   */
  @Test
  fun aResolverAskingWithOtherVariablesGetsTheirFieldKey() = runTest {
    val otherVariables = Executable.Variables(mapOf("size" to 128))
    val readsTheOtherSize = object : CacheResolver {
      override fun resolveField(context: ResolverContext): Any? {
        if (context.field.name != "avatar") return DefaultCacheResolver.resolveField(context)
        val fieldKey = context.fieldKeyGenerator.getFieldKey(FieldKeyContext(context.parentType, context.field, otherVariables))
        return context.parent[fieldKey]
      }
    }
    val cacheManager = cacheManager(cacheResolver = readsTheOtherSize)
    cacheManager.writeOperation(UsersWithAvatarsQuery(size = 64), UsersWithAvatarsQuery.Data(users = listOf(UsersWithAvatarsQuery.User("1", "small"))))
    cacheManager.writeOperation(UsersWithAvatarsQuery(size = 128), UsersWithAvatarsQuery.Data(users = listOf(UsersWithAvatarsQuery.User("1", "large"))))

    assertEquals("large", cacheManager.readOperation(UsersWithAvatarsQuery(size = 64)).data!!.users.single().avatar)
  }
}
