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
import com.apollographql.cache.normalized.api.isRootKey
import com.apollographql.cache.normalized.cacheMissException
import kotlin.jvm.JvmSuppressWildcards

/**
 * A node in the tree of response paths.
 *
 * The paths of a response all share prefixes, so they are interned into a tree rather than held as
 * lists: appending a segment is a lookup on the parent node instead of a copy of the whole path, and
 * keying a map on a path hashes an identity instead of walking its segments. Every path is also asked
 * for more than once - the reader builds one per value that can hold a reference, then walks them all
 * again to assemble the result - and interning hands back the node built the first time instead of
 * rebuilding the list.
 *
 * Scalar values get no node: nothing is ever looked up at their path, and the path of a cache miss is
 * built from its parent's (see [asList]).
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

  /**
   * The child of this path at [segment], or null if none was appended. A path that was never appended
   * to the tree holds no reference to replace, and is not created just to find that out.
   */
  fun childOrNull(segment: Any): ResponsePath? = children?.get(segment)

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
   * This path as a list of segments, root first, followed by [lastSegment] if given. Only needed to
   * fill in the `path` of the errors reported for cache misses.
   */
  fun asList(lastSegment: Any? = null): List<Any> {
    val segments = mutableListOf<Any>()
    if (lastSegment != null) segments.add(lastSegment)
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
 * [parent] followed by [last], as a view rather than a copy.
 *
 * Every field read gets the path of fields leading to it, for [ResolverContext.path], and that path is
 * its parent's plus itself. Copying the parent's into a new list for every field costs a list as deep
 * as the field, where this costs one small object.
 */
internal class FieldPath(
    private val parent: List<CompiledField>,
    private val last: CompiledField,
) : AbstractList<CompiledField>() {
  override val size: Int = parent.size + 1

  override fun get(index: Int): CompiledField = if (index == parent.size) last else parent[index]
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
   *
   * The maps are built by this reader for this read alone, which is what lets
   * [CacheBatchReaderData.toMap] complete them in place rather than copy them.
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
  private val dependentKeys: DependentKeys? = if (collectDependentKeys) DependentKeys() else null

  /**
   * Field keys, indexed by parent type name then by field. Computing one encodes the field's arguments
   * to JSON, and the objects of a list are all read with the same fields.
   *
   * [CompiledField] has no `equals`, so the inner maps key on instance identity. The fields read are
   * the ones [collectAndMergeSameDirectives] caches, so they are the same instances for every object of
   * a list.
   */
  private val fieldKeys = mutableMapOf<String, MutableMap<CompiledField, String>>()

  /**
   * The [FieldKeyGenerator] handed to the [CacheResolver], answering from [fieldKeys].
   *
   * The resolvers generate the key of every field they resolve, and `CacheControlCacheResolver` does
   * so twice, so without this a field's arguments are encoded once per object read, or twice.
   * The answer only depends on the field, its parent type and the variables, which are the read's own
   * unless a resolver passes others, in which case it is not memoized.
   */
  private val memoizingFieldKeyGenerator = object : FieldKeyGenerator {
    override fun getFieldKey(context: FieldKeyContext): String {
      return if (context.variables === variables) {
        memoizedFieldKey(context.parentType, context.field)
      } else {
        fieldKeyGenerator.getFieldKey(context)
      }
    }
  }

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
                cacheMissError(CacheMissException(key = pendingReference.key.keyToString(), fieldName = null, stale = false), pendingReference.path)
              hasErrors = true
              return@forEach
            }
          }
        }

        val collectedFields =
          collectAndMergeSameDirectives(pendingReference.selections, pendingReference.parentType, variables, record["__typename"] as? String)

        val recordDependentKeys = dependentKeys?.record(record.key.keyToString())
            ?.takeIf { dependentKeys.isNewRead(it, collectedFields) }

        val map = LinkedHashMap<String, Any?>(mapCapacity(collectedFields.size))
        for (field in collectedFields) {
          if (field.shouldSkip(variables.valueMap)) {
            continue
          }

          recordDependentKeys?.fieldKeys?.add(memoizedFieldKey(pendingReference.parentType, field))

          val fieldPath = FieldPath(pendingReference.fieldPath, field)
          val value = try {
            cacheResolver.resolveField(
                ResolverContext(
                    field = field,
                    variables = variables,
                    parent = record,
                    parentKey = record.key,
                    parentType = pendingReference.parentType,
                    cacheHeaders = cacheHeaders,
                    fieldKeyGenerator = memoizingFieldKeyGenerator,
                    path = fieldPath,
                ),
            ).unwrap()
          } catch (e: CacheMissException) {
            if (e.stale) isStale = true
            if (cacheMissesAsException) {
              throw e
            } else {
              hasErrors = true
              cacheMissError(e, pendingReference.path, field.responseName)
            }
          }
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
          value.registerCacheKeys(pendingReference.path, field.responseName, fieldPath, field.selections, field.type.rawType().name)

          map[field.responseName] = value
        }

        val existing = data[pendingReference.path]
        if (existing is Map<*, *>) {
          /**
           * In the presence of include directives, we might already have read some data.
           * In that case, we need to merge them.
           *
           * Note1: if a key is present in both the existing and the new data, we expect the
           * value to be the same.
           * Note2: we're not deep merging because the reader reads normalized records. The only
           * case where there can be a nested map is scalar, and we expect the values to be the
           * same as in Note1.
           * See https://github.com/apollographql/apollo-kotlin/issues/6901
           */
          @Suppress("UNCHECKED_CAST")
          (existing as MutableMap<String, Any?>).putAll(map)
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
   * Registers the references held by this value, found at [segment] of [parentPath], to be read at the
   * next level.
   *
   * Only values that can hold a reference get a node in the path tree: a scalar never needs one.
   */
  private fun Any?.registerCacheKeys(
      parentPath: ResponsePath,
      segment: Any,
      fieldPath: List<CompiledField>,
      selections: List<CompiledSelection>,
      parentType: String,
  ) {
    when (this) {
      is CacheKey -> {
        pendingReferences.add(
            PendingReference(
                key = this,
                selections = selections,
                parentType = parentType,
                path = parentPath.append(segment),
                fieldPath = fieldPath,
            ),
        )
      }

      is List<*> -> {
        var path: ResponsePath? = null
        forEachIndexed { index, value ->
          if (value.canHoldReferences()) {
            if (path == null) path = parentPath.append(segment)
            value.registerCacheKeys(path!!, index, fieldPath, selections, parentType)
          }
        }
      }

      is Map<*, *> -> {
        // An embedded object, or a custom scalar represented as a Map, which selects no fields.
        @Suppress("UNCHECKED_CAST")
        this as Map<String, @JvmSuppressWildcards Any?>
        val collectedFields = collectAndMergeSameDirectives(selections, parentType, variables, get("__typename") as? String)
        if (collectedFields.isEmpty()) {
          return
        }
        val path = parentPath.append(segment)
        for (field in collectedFields) {
          if (field.shouldSkip(variables.valueMap)) {
            continue
          }

          // The embedded object's fields are resolved to find the references they hold. The map itself
          // is what the result holds, so the values are not kept.
          val fieldFieldPath = FieldPath(fieldPath, field)
          val value = try {
            cacheResolver.resolveField(
                ResolverContext(
                    field = field,
                    variables = variables,
                    parent = this,
                    parentKey = CacheKey(""),
                    parentType = parentType,
                    cacheHeaders = cacheHeaders,
                    fieldKeyGenerator = memoizingFieldKeyGenerator,
                    path = fieldFieldPath,
                ),
            ).unwrap()
          } catch (e: CacheMissException) {
            if (e.stale) isStale = true
            if (cacheMissesAsException) {
              throw e
            } else {
              hasErrors = true
              // Not kept either, so no error is built for it.
              null
            }
          }
          value.registerCacheKeys(path, field.responseName, fieldFieldPath, field.selections, field.type.rawType().name)
        }
      }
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
      val dependentKeys: DependentKeys? = null,
  ) {
    private var withErrors = true
    private var consumed = false

    /**
     * Assembles the objects read into a single tree, replacing each reference with the object read for
     * it.
     *
     * The objects read are maps the reader built for this read alone, so they are completed in place
     * and handed over rather than copied. A value that came from a record as is - a list, an embedded
     * object, a custom scalar - is shared with that record, so it is copied, and only if something in
     * it is replaced.
     *
     * Can only be called once, as it hands over the maps it completes.
     */
    @Suppress("UNCHECKED_CAST")
    internal fun toMap(withErrors: Boolean = true): DataWithErrors {
      check(!consumed) { "toMap() can only be called once" }
      consumed = true
      this.withErrors = withErrors
      return data[rootPath].completeObject(rootPath) as DataWithErrors
    }

    /**
     * Completes this value of [data], read at [path]: an object map built by the reader, an [Error],
     * or null if nothing was read there.
     */
    private fun Any?.completeObject(path: ResponsePath): Any? {
      if (this !is Map<*, *>) {
        return replaceCacheKeys(null, "")
      }
      @Suppress("UNCHECKED_CAST")
      for (entry in (this as MutableMap<String, Any?>).entries) {
        val value = entry.value
        val replaced = value.replaceCacheKeys(path, entry.key)
        if (replaced !== value) {
          entry.setValue(replaced)
        }
      }
      return this
    }

    /**
     * This value, found at [segment] of [parentPath], with the references it holds replaced, or this
     * same instance if nothing in it is replaced.
     *
     * [parentPath] is null for a value that has no node in the path tree, which therefore holds no
     * reference that was read.
     */
    private fun Any?.replaceCacheKeys(parentPath: ResponsePath?, segment: Any): Any? {
      return when (this) {
        is CacheKey -> {
          val path = parentPath?.childOrNull(segment) ?: return null
          data[path].completeObject(path)
        }

        is List<*> -> {
          val path = parentPath?.childOrNull(segment)
          var copy: ArrayList<Any?>? = null
          var index = 0
          for (item in this) {
            val replaced = item.replaceCacheKeys(path, index)
            if (copy == null && replaced !== item) {
              copy = ArrayList(size)
              for (i in 0 until index) {
                copy.add(this[i])
              }
            }
            copy?.add(replaced)
            index++
          }
          copy ?: this
        }

        is Map<*, *> -> {
          // This will traverse Map custom scalars but this is ok as it shouldn't contain any CacheKey
          val path = parentPath?.childOrNull(segment)
          var copy: LinkedHashMap<Any?, Any?>? = null
          for (entry in entries) {
            val value = entry.value
            val replaced = value.replaceCacheKeys(path, entry.key as String)
            if (replaced !== value) {
              if (copy == null) copy = LinkedHashMap(this)
              copy[entry.key] = replaced
            }
          }
          copy ?: this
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

  private fun cacheMissError(exception: CacheMissException, path: ResponsePath, lastSegment: Any? = null): Error {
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
        .path(path = path.asList(lastSegment))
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

/**
 * Whether a value read from a record can hold a reference to another record, directly or not.
 */
private fun Any?.canHoldReferences(): Boolean = this is CacheKey || this is List<*> || this is Map<*, *>

/**
 * The capacity to give a [LinkedHashMap] that is about to receive [size] entries, so that it does not
 * rehash on the way there.
 */
private fun mapCapacity(size: Int): Int = (size / 0.75f).toInt() + 1
