package test

import cache.include.EmbeddedObjectSelectedTwiceQuery
import cache.include.EmbeddedObjectsQuery
import cache.include.fragment.HeadquartersCity
import com.apollographql.apollo.exception.CacheMissException
import com.apollographql.cache.normalized.CacheManager
import com.apollographql.cache.normalized.api.ApolloCacheHeaders
import com.apollographql.cache.normalized.api.CacheHeaders
import com.apollographql.cache.normalized.api.CacheKey
import com.apollographql.cache.normalized.api.CacheKeyGenerator
import com.apollographql.cache.normalized.api.CacheKeyGeneratorContext
import com.apollographql.cache.normalized.api.CacheResolver
import com.apollographql.cache.normalized.api.DefaultCacheResolver
import com.apollographql.cache.normalized.api.EmbeddedFieldsContext
import com.apollographql.cache.normalized.api.EmbeddedFieldsProvider
import com.apollographql.cache.normalized.api.NormalizedCacheFactory
import com.apollographql.cache.normalized.api.ResolverContext
import com.apollographql.cache.normalized.memory.MemoryCacheFactory
import com.apollographql.cache.normalized.testing.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull

/**
 * An embedded object is stored in its parent's record as a map of its fields under their field keys,
 * and must read back under its fields' response names, as a record does. The two only coincide for a
 * field with no arguments and no alias, which used to be the only kind of field an embedded object
 * could hold and still be read back.
 */
open class EmbeddedFieldsTest {
  protected open fun normalizedCacheFactory(): NormalizedCacheFactory = MemoryCacheFactory()

  private object TypenameAndIdKeys : CacheKeyGenerator {
    override fun cacheKeyForObject(obj: Map<String, Any?>, context: CacheKeyGeneratorContext): CacheKey? {
      val typename = obj["__typename"] as? String ?: return null
      val id = obj["id"] as? String ?: return null
      return CacheKey(typename, id)
    }
  }

  private object Embedded : EmbeddedFieldsProvider {
    private val embeddedFields = setOf("headquarters", "offices", "address")

    override fun isEmbedded(context: EmbeddedFieldsContext) = context.field.name in embeddedFields
  }

  private fun cacheManager(cacheResolver: CacheResolver = DefaultCacheResolver) = CacheManager(
      normalizedCacheFactory = normalizedCacheFactory(),
      cacheKeyGenerator = TypenameAndIdKeys,
      cacheResolver = cacheResolver,
      embeddedFieldsProvider = Embedded,
  )

  private fun query(
      size: Int = 64,
      uppercase: Boolean = true,
      lang: String = "fr",
      withStreet: Boolean = true,
      withOffices: Boolean = true,
  ) = EmbeddedObjectsQuery(size = size, uppercase = uppercase, lang = lang, withStreet = withStreet, withOffices = withOffices)

  private fun data(
      logo: String = "logo64",
      city: String = "PARIS",
      street: String? = "1 rue de Rivoli",
      label: String = "Bureau",
      offices: Boolean = true,
  ) = EmbeddedObjectsQuery.Data(
      organizations = List(2) { index ->
        EmbeddedObjectsQuery.Organization(
            __typename = "Organization",
            id = "o$index",
            name = "Organization $index",
            logo = "$logo-$index",
            hq = EmbeddedObjectsQuery.Hq(street = street, city = "$city-$index", lowercaseCity = "paris-$index"),
            offices = if (offices) {
              List(2) { office ->
                EmbeddedObjectsQuery.Office(
                    __typename = "Office",
                    id = "o$index-$office",
                    label = "$label $index-$office",
                    englishLabel = "Office $index-$office",
                    address = EmbeddedObjectsQuery.Address(street = "$office avenue", city = "$city-$index-$office"),
                    manager = EmbeddedObjectsQuery.Manager(__typename = "Person", id = "p$office", name = "Person $office"),
                )
              }
            } else {
              null
            },
        )
      },
  )

  private suspend fun CacheManager.record(key: CacheKey) = accessCache { it.loadRecord(key, CacheHeaders.NONE) }

  @Test
  fun embeddedObjectsReadBackWithArgumentsAliasesAndVariables() = runTest {
    val cacheManager = cacheManager()
    val data = data()
    cacheManager.writeOperation(query(), data)

    // The embedded objects are part of their parent's record, the reference they hold is not.
    assertNull(cacheManager.record(CacheKey("Office", "o0-0")))
    assertEquals("Person 0", cacheManager.record(CacheKey("Person", "p0"))?.get("name"))

    assertEquals(data, cacheManager.readOperation(query()).data)
  }

  /**
   * The case that first showed the problem: a field with an argument in an embedded object.
   */
  @Test
  fun anEmbeddedFieldWithAnArgumentReadsBack() = runTest {
    val cacheManager = cacheManager()
    cacheManager.writeOperation(query(uppercase = true), data(city = "PARIS"))
    assertEquals("PARIS-1", cacheManager.readOperation(query(uppercase = true)).data!!.organizations[1].hq.city)

    // An embedded object is a single field value of its parent, which the next write replaces whole.
    cacheManager.writeOperation(query(uppercase = false), data(city = "paris"))
    assertEquals("paris-1", cacheManager.readOperation(query(uppercase = false)).data!!.organizations[1].hq.city)
    assertEquals("paris-1-0", cacheManager.readOperation(query(uppercase = false)).data!!.organizations[1].offices!![0].address.city)
  }

  @Test
  fun conditionsInsideAndOnEmbeddedObjects() = runTest {
    val cacheManager = cacheManager()
    val withoutStreetOrOffices = data(street = null, offices = false)
    cacheManager.writeOperation(query(withStreet = false, withOffices = false), withoutStreetOrOffices)

    assertEquals(withoutStreetOrOffices, cacheManager.readOperation(query(withStreet = false, withOffices = false)).data)

    // Neither was written, so asking for them is a cache miss rather than a null.
    assertIs<CacheMissException>(cacheManager.readOperation(query(withStreet = true, withOffices = false)).exception)
    assertIs<CacheMissException>(cacheManager.readOperation(query(withStreet = false, withOffices = true)).exception)
  }

  /**
   * The two selections of `headquarters` each read only their own fields, which must be merged rather
   * than have one replace the other.
   */
  @Test
  fun anEmbeddedObjectSelectedTwiceIsMerged() = runTest {
    val cacheManager = cacheManager()
    val operation = EmbeddedObjectSelectedTwiceQuery(withCity = true)
    val data = EmbeddedObjectSelectedTwiceQuery.Data(
        organizations = listOf(
            EmbeddedObjectSelectedTwiceQuery.Organization(
                __typename = "Organization",
                id = "o0",
                headquarters = EmbeddedObjectSelectedTwiceQuery.Headquarters(street = "1 rue de Rivoli"),
                headquartersCity = HeadquartersCity(headquarters = HeadquartersCity.Headquarters(city = "PARIS")),
            ),
        ),
    )
    cacheManager.writeOperation(operation, data)

    assertEquals(data, cacheManager.readOperation(operation).data)
  }

  /**
   * A miss inside an embedded object is reported at its own path, like a miss in a record.
   */
  @Test
  fun aMissInsideAnEmbeddedObjectIsReportedAtItsPath() = runTest {
    val cacheManager = cacheManager()
    cacheManager.writeOperation(query(lang = "fr"), data())

    val response = cacheManager.readOperation(
        query(lang = "de"),
        cacheHeaders = CacheHeaders.Builder().addHeader(ApolloCacheHeaders.CACHE_MISSES_AS_EXCEPTION, "false").build(),
    )
    // `label` is non-null, so the first miss propagates up to the data, and is the only one reported.
    assertNull(response.data)
    assertEquals(listOf(listOf<Any>("organizations", 0, "offices", 0, "label")), response.errors?.map { it.path })
    assertIs<CacheMissException>(cacheManager.readOperation(query(lang = "de")).exception)
  }

  /**
   * The fields of an embedded object are resolved by the [CacheResolver], whose answer is the one read.
   */
  @Test
  fun aCustomResolverResolvesEmbeddedFields() = runTest {
    val resolver = object : CacheResolver {
      override fun resolveField(context: ResolverContext): Any? {
        if (context.parentType == "Address" && context.field.name == "street") {
          return "Resolved street"
        }
        return DefaultCacheResolver.resolveField(context)
      }
    }
    val cacheManager = cacheManager(resolver)
    cacheManager.writeOperation(query(), data())

    val organization = cacheManager.readOperation(query()).data!!.organizations[0]
    assertEquals("Resolved street", organization.hq.street)
    assertEquals("Resolved street", organization.offices!![1].address.street)
  }
}
