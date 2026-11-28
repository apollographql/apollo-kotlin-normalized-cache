package com.apollographql.cache.normalized.internal

import com.apollographql.apollo.api.CompiledField
import com.apollographql.apollo.api.CompiledFragment
import com.apollographql.apollo.api.CompiledSelection
import com.apollographql.apollo.api.Error
import com.apollographql.apollo.api.Executable
import com.apollographql.apollo.exception.ApolloGraphQLException
import com.apollographql.apollo.exception.CacheMissException
import com.apollographql.cache.normalized.api.ApolloCacheHeaders
import com.apollographql.cache.normalized.api.CacheHeaders
import com.apollographql.cache.normalized.api.CacheKey
import com.apollographql.cache.normalized.api.CacheResolver
import com.apollographql.cache.normalized.api.DataWithErrors
import com.apollographql.cache.normalized.api.FieldKeyContext
import com.apollographql.cache.normalized.api.FieldKeyGenerator
import com.apollographql.cache.normalized.api.ReadOnlyNormalizedCache
import com.apollographql.cache.normalized.api.Record
import com.apollographql.cache.normalized.api.ResolverContext
import com.apollographql.cache.normalized.api.fieldKey
import com.apollographql.cache.normalized.api.isRootKey
import com.apollographql.cache.normalized.cacheMissException
import kotlin.jvm.JvmSuppressWildcards

/**
 * A node in the tree of response paths.
 *
 * The paths of a response all share prefixes, so they are interned into a tree rather than held as
 * lists: appending a segment is a lookup on the parent node instead of a copy of the whole path, and
 * keying a map on a path hashes an identity instead of walking its segments. Every path is also asked
 * for more than once - the reader builds one per field of every object it reads, then walks them all
 * again to assemble the result - and interning hands back the node built the first time instead of
 * rebuilding the list.
 *
 * Two paths are the same node if and only if they have the same segments, which is what lets identity
 * stand in for equality.
 *
 * [append] mutates the tree, so a tree belongs to the single read that builds it.
 */
internal class ResponsePath private constructor(
    private val parent: ResponsePath?,
    private val segment: Any?,
) {
  private var children: MutableMap<Any, ResponsePath>? = null

  fun append(segment: Any): ResponsePath {
    var children = this.children
    if (children == null) {
      // Only composite fields ever get children, so leaves carry no map at all.
      children = mutableMapOf()
      this.children = children
    }
    var child = children[segment]
    if (child == null) {
      child = ResponsePath(parent = this, segment = segment)
      children[segment] = child
    }
    return child
  }

  /**
   * This path as a list of segments, root first. Only needed to fill in the `path` of the errors
   * reported for cache misses.
   */
  fun asList(): List<Any> {
    val segments = mutableListOf<Any>()
    var node: ResponsePath = this
    while (true) {
      val parent = node.parent ?: break
      segments.add(node.segment!!)
      node = parent
    }
    segments.reverse()
    return segments
  }

  override fun toString(): String = asList().joinToString(".")

  companion object {
    fun root(): ResponsePath = ResponsePath(parent = null, segment = null)
  }
}

/**
 * A resolver that solves the "N+1" problem by batching all SQL queries at a given depth.
 * It respects skip/include directives.
 */
internal class CacheBatchReader(
    private val cache: ReadOnlyNormalizedCache,
    private val rootKey: CacheKey,
    private val variables: Executable.Variables,
    private val cacheResolver: CacheResolver,
    private val cacheHeaders: CacheHeaders,
    private val rootSelections: List<CompiledSelection>,
    private val rootField: CompiledField,
    private val fieldKeyGenerator: FieldKeyGenerator,

    /**
     * If true, cache misses throw [CacheMissException], otherwise they are returned inside the [DataWithErrors].
     */
    private val cacheMissesAsException: Boolean,

    /**
     * If true, cached server errors throw [ApolloGraphQLException], otherwise they are returned inside the [DataWithErrors].
     */
    private val serverErrorsAsException: Boolean,

    /**
     * If true, [CacheBatchReaderData.dependentKeys] holds the field keys that were read.
     */
    private val collectDependentKeys: Boolean = false,
) {
  /**
   * @param key: the key of the record we need to fetch
   * @param path: the path where this pending reference needs to be inserted
   */
  class PendingReference(
      val key: CacheKey,
      val path: ResponsePath,
      val fieldPath: List<CompiledField>,
      val selections: List<CompiledSelection>,
      val parentType: String,
  )

  private val rootPath = ResponsePath.root()

  /**
   * The objects read from the cache, as a `Map<String, Any?>` with only the fields that are selected and maybe some values changed.
   * Can also be an [Error] in case of a cache miss.
   * The key is the path to the object.
   */
  private val data = mutableMapOf<ResponsePath, Any>()

  /**
   * True if at least one of the resolved fields is stale
   */
  private var isStale = false

  /**
   * True if at least one of the resolved fields is an Error, or if a cache miss happened
   */
  private var hasErrors = false

  private val pendingReferences = mutableListOf<PendingReference>()

  /**
   * The field keys read, or null if they were not asked for.
   */
  private val dependentKeys: MutableSet<String>? = if (collectDependentKeys) mutableSetOf() else null

  /**
   * Field keys, indexed by parent type name then by field. Computing one encodes the field's arguments
   * to JSON, and the objects of a list are all read with the same fields.
   *
   * [CompiledField] has no `equals`, so the inner maps key on instance identity. Only populated when
   * [dependentKeys] is, as the field keys the resolver computes are its own.
   */
  private val fieldKeys = mutableMapOf<String, MutableMap<CompiledField, String>>()

  private fun memoizedFieldKey(parentType: String, field: CompiledField): String {
    val keys = fieldKeys.getOrPut(parentType) { mutableMapOf() }
    var fieldKey = keys[field]
    if (fieldKey == null) {
      fieldKey = fieldKeyGenerator.getFieldKey(FieldKeyContext(parentType, field, variables))
      keys[field] = fieldKey
    }
    return fieldKey
  }

  private class CollectState(val variables: Executable.Variables) {
    val fields = mutableListOf<CompiledField>()
  }

  private fun collect(selections: List<CompiledSelection>, parentType: String, typename: String?, state: CollectState) {
    selections.forEach { compiledSelection ->
      when (compiledSelection) {
        is CompiledField -> {
          state.fields.add(compiledSelection)
        }

        is CompiledFragment -> {
          if ((typename in compiledSelection.possibleTypes || compiledSelection.typeCondition == parentType) && !compiledSelection.shouldSkip(state.variables.valueMap)) {
            collect(compiledSelection.selections, parentType, typename, state)
          }
        }
      }
    }
  }

  /**
   * Collected fields, indexed by the selections they were collected from, then by the `__typename` of
   * the object they were collected for.
   *
   * Collecting walks the whole selection set, and tests every fragment against its possible types.
   * The objects of a list all share the same selections, so the result is reused rather than
   * collected again for each of them.
   *
   * A selection set belongs to exactly one parent type, so `parentType` is not part of the key.
   * Neither [CompiledField] nor [CompiledFragment] overrides `equals`, which makes the outer lookup a
   * shallow, identity-based comparison of the selections: it never descends into fragments.
   */
  private val collectedFields = mutableMapOf<List<CompiledSelection>, MutableMap<String?, List<CompiledField>>>()

  private fun collectAndMergeSameDirectives(
      selections: List<CompiledSelection>,
      parentType: String,
      variables: Executable.Variables,
      typename: String?,
  ): List<CompiledField> {
    return collectedFields.getOrPut(selections) { mutableMapOf() }.getOrPut(typename) {
      collectAndMergeSameDirectivesUncached(selections, parentType, variables, typename)
    }
  }

  private fun collectAndMergeSameDirectivesUncached(
      selections: List<CompiledSelection>,
      parentType: String,
      variables: Executable.Variables,
      typename: String?,
  ): List<CompiledField> {
    val state = CollectState(variables)
    collect(selections, parentType, typename, state)
    val fields = state.fields
    // Optimization: no need to merge when every field has its own response name.
    val responseNames = HashSet<String>()
    var hasSameResponseName = false
    for (field in fields) {
      if (!responseNames.add(field.responseName)) {
        hasSameResponseName = true
        break
      }
    }
    if (!hasSameResponseName) {
      return fields
    }
    return fields.groupBy { (it.responseName) to it.condition }.values.map { sameDirectives ->
      sameDirectives.first().newBuilder().selections(sameDirectives.flatMap { it.selections }).build()
    }
  }

  suspend fun collectData(): CacheBatchReaderData {
    pendingReferences.add(
        PendingReference(
            key = rootKey,
            selections = rootSelections,
            parentType = rootField.type.rawType().name,
            path = rootPath,
            fieldPath = listOf(rootField),
        ),
    )

    while (pendingReferences.isNotEmpty()) {
      val records: Map<CacheKey, Record> = cache.loadRecords(pendingReferences.map { it.key }, cacheHeaders)
          .associateBy { it.key }
      val copy = pendingReferences.toList()
      pendingReferences.clear()
      copy.forEach { pendingReference ->
        var record = records[pendingReference.key]
        if (record == null) {
          if (pendingReference.key.isRootKey()) {
            // This happens the very first time we read the cache
            record = Record(pendingReference.key, emptyMap())
          } else {
            if (cacheMissesAsException) {
              throw CacheMissException(pendingReference.key.keyToString())
            } else {
              data[pendingReference.path] =
                cacheMissError(CacheMissException(key = pendingReference.key.keyToString(), fieldName = null, stale = false), path = pendingReference.path)
              hasErrors = true
              return@forEach
            }
          }
        }

        val collectedFields =
          collectAndMergeSameDirectives(pendingReference.selections, pendingReference.parentType, variables, record["__typename"] as? String)

        val map = collectedFields.mapNotNull {
          if (it.shouldSkip(variables.valueMap)) {
            return@mapNotNull null
          }

          dependentKeys?.add(record.key.fieldKey(memoizedFieldKey(pendingReference.parentType, it)))

          val valuePath = pendingReference.path.append(it.responseName)
          val value = try {
            cacheResolver.resolveField(
                ResolverContext(
                    field = it,
                    variables = variables,
                    parent = record,
                    parentKey = record.key,
                    parentType = pendingReference.parentType,
                    cacheHeaders = cacheHeaders,
                    fieldKeyGenerator = fieldKeyGenerator,
                    path = pendingReference.fieldPath + it,
                ),
            ).unwrap()
          } catch (e: CacheMissException) {
            if (e.stale) isStale = true
            if (cacheMissesAsException) {
              throw e
            } else {
              hasErrors = true
              cacheMissError(e, valuePath)
            }
          }.also { value ->
            if (!hasErrors) {
              val serverError = value.firstError()
              if (serverError != null) {
                if (serverErrorsAsException) {
                  throw ApolloGraphQLException(serverError)
                } else {
                  hasErrors = true
                }
              }
            }
          }
          val resolved = value.resolveNested(valuePath, pendingReference.fieldPath + it, it.selections, it.type.rawType().name)

          it.responseName to resolved
        }.fold(LinkedHashMap<String, Any?>()) { map, (responseName, value) ->
          map.putMerged(responseName, value)
          map
        }

        if (data.contains(pendingReference.path) && data[pendingReference.path] is Map<*, *>) {
          /**
           * In the presence of include directives, we might already have read some data.
           * In that case, we need to merge them.
           *
           * Note1: if a key is present in both the existing and the new data, we expect the
           * value to be the same, or to be the same embedded object read with other selections.
           * Note2: the reader reads normalized records, so the only nested maps are embedded
           * objects, which are merged, and scalars, which we expect to be the same as in Note1.
           * See https://github.com/apollographql/apollo-kotlin/issues/6901
           */
          @Suppress("UNCHECKED_CAST")
          val merged = LinkedHashMap(data[pendingReference.path] as Map<String, Any?>)
          for ((responseName, value) in map) {
            merged.putMerged(responseName, value)
          }
          data[pendingReference.path] = merged
        } else {
          data[pendingReference.path] = map
        }
      }
    }

    return CacheBatchReaderData(
        data = data,
        rootPath = rootPath,
        cacheHeaders = CacheHeaders.Builder().apply { if (isStale) addHeader(ApolloCacheHeaders.STALE, "true") }.build(),
        hasErrors = hasErrors,
        dependentKeys = dependentKeys,
    )
  }

  private fun Any?.unwrap(): Any? {
    return when (this) {
      is CacheResolver.ResolvedValue -> {
        if (cacheHeaders.headerValue(ApolloCacheHeaders.STALE) == "true") {
          isStale = true
        }
        this.value
      }

      else -> {
        this
      }
    }
  }

  /**
   * This value, found at [path], as it goes in the result: references are registered to be read at the
   * next level, and embedded objects are read in place.
   *
   * An embedded object is stored in its parent's record as a map of its fields under their field keys,
   * like a record of its own, while the result holds objects under their fields' response names. So it
   * is read like a record is - each selected field resolved by the [CacheResolver] - into a new map,
   * rather than handed over as stored, which would only read back when every field key happens to be
   * its response name: not for a field with arguments, nor an alias.
   *
   * @param selections the selections of the field this value is for. Empty for a scalar, including a
   * custom scalar represented as a map or a list, which is returned as is.
   */
  private fun Any?.resolveNested(
      path: ResponsePath,
      fieldPath: List<CompiledField>,
      selections: List<CompiledSelection>,
      parentType: String,
  ): Any? {
    return when (this) {
      is CacheKey -> {
        pendingReferences.add(
            PendingReference(
                key = this,
                selections = selections,
                parentType = parentType,
                path = path,
                fieldPath = fieldPath,
            ),
        )
        this
      }

      is List<*> -> {
        if (selections.isEmpty()) {
          return this
        }
        mapIndexed { index, value ->
          value.resolveNested(path.append(index), fieldPath, selections, parentType)
        }
      }

      is Map<*, *> -> {
        if (selections.isEmpty()) {
          return this
        }
        @Suppress("UNCHECKED_CAST")
        (this as Map<String, @JvmSuppressWildcards Any?>).readEmbedded(path, fieldPath, selections, parentType)
      }

      else -> this
    }
  }

  /**
   * Reads the fields selected on this embedded object, keyed by response name.
   */
  private fun Map<String, @JvmSuppressWildcards Any?>.readEmbedded(
      path: ResponsePath,
      fieldPath: List<CompiledField>,
      selections: List<CompiledSelection>,
      parentType: String,
  ): Map<String, Any?> {
    val collectedFields = collectAndMergeSameDirectives(selections, parentType, variables, get("__typename") as? String)
    val map = LinkedHashMap<String, Any?>()
    for (field in collectedFields) {
      if (field.shouldSkip(variables.valueMap)) {
        continue
      }

      val valuePath = path.append(field.responseName)
      val value = try {
        cacheResolver.resolveField(
            ResolverContext(
                field = field,
                variables = variables,
                parent = this,
                parentKey = CacheKey(""),
                parentType = parentType,
                cacheHeaders = cacheHeaders,
                fieldKeyGenerator = fieldKeyGenerator,
                path = fieldPath + field,
            ),
        ).unwrap()
      } catch (e: CacheMissException) {
        if (e.stale) isStale = true
        if (cacheMissesAsException) {
          throw e
        } else {
          hasErrors = true
          cacheMissError(e, valuePath)
        }
      }
      map.putMerged(
          field.responseName,
          value.resolveNested(valuePath, fieldPath + field, field.selections, field.type.rawType().name),
      )
    }
    return map
  }

  /**
   * Puts [value] at [responseName], merging it with the value already there.
   *
   * A response name selected more than once with different conditions is read once per condition,
   * and the selections of an embedded object can differ between those reads: each read holds only the
   * fields it selected, so they are merged rather than one replacing the other. Anything else read
   * twice is the same value both times.
   */
  private fun MutableMap<String, Any?>.putMerged(responseName: String, value: Any?) {
    if (!containsKey(responseName)) {
      put(responseName, value)
    } else {
      put(responseName, mergeRead(get(responseName), value))
    }
  }

  private fun mergeRead(existing: Any?, value: Any?): Any? {
    return when {
      existing is Map<*, *> && value is Map<*, *> -> {
        @Suppress("UNCHECKED_CAST")
        val merged = LinkedHashMap(existing as Map<String, Any?>)
        @Suppress("UNCHECKED_CAST")
        for ((key, item) in value as Map<String, Any?>) {
          merged.putMerged(key, item)
        }
        merged
      }

      existing is List<*> && value is List<*> && existing.size == value.size -> {
        existing.zip(value) { a, b -> mergeRead(a, b) }
      }

      else -> value
    }
  }
  internal class CacheBatchReaderData(
      private val data: Map<ResponsePath, Any>,
      private val rootPath: ResponsePath,
      val cacheHeaders: CacheHeaders,
      val hasErrors: Boolean,

      /**
       * The field keys the data was read from, or null if the read was not asked to collect them.
       */
      val dependentKeys: Set<String>? = null,
  ) {
    @Suppress("UNCHECKED_CAST")
    internal fun toMap(withErrors: Boolean = true): DataWithErrors {
      return data[rootPath].replaceCacheKeys(rootPath, withErrors) as DataWithErrors
    }

    private fun Any?.replaceCacheKeys(path: ResponsePath, withErrors: Boolean): Any? {
      return when (this) {
        is CacheKey -> {
          data[path].replaceCacheKeys(path, withErrors)
        }

        is List<*> -> {
          mapIndexed { index, src ->
            src.replaceCacheKeys(path.append(index), withErrors)
          }
        }

        is Map<*, *> -> {
          // This will traverse Map custom scalars but this is ok as it shouldn't contain any CacheKey
          mapValues {
            it.value.replaceCacheKeys(path.append(it.key as String), withErrors)
          }
        }

        is Error -> {
          if (withErrors) {
            this
          } else {
            null
          }
        }

        else -> {
          // Scalar value
          this
        }
      }
    }
  }

  private fun cacheMissError(exception: CacheMissException, path: ResponsePath): Error {
    val message = if (exception.fieldName == null) {
      "Object '${exception.key}' not found in the cache"
    } else {
      if (exception.stale) {
        "Field '${exception.fieldName}' on object '${exception.key}' is stale in the cache"
      } else {
        "Object '${exception.key}' has no field named '${exception.fieldName}' in the cache"
      }
    }
    return Error.Builder(message)
        .path(path = path.asList())
        .cacheMissException(exception)
        .build()
  }

  /**
   * The first [Error] in this value, or null if it holds none.
   *
   * Called for every field read, where the overwhelming majority of values are scalars holding no
   * error at all, so it recurses rather than allocating a work queue to walk them with.
   */
  internal fun Any?.firstError(): Error? {
    when (this) {
      is Error -> return this
      is List<*> -> {
        for (item in this) {
          item.firstError()?.let { return it }
        }
      }
      // Embedded fields can be represented as Maps
      is Map<*, *> -> {
        for (value in values) {
          value.firstError()?.let { return it }
        }
      }
    }
    return null
  }
}
