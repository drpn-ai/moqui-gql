package org.moqui.gql

import graphql.ExecutionResult
import graphql.GraphQLError
import graphql.GraphqlErrorBuilder
import graphql.execution.AbortExecutionException
import graphql.execution.ExecutionContext as GraphQLExecutionContext
import graphql.execution.instrumentation.InstrumentationContext
import graphql.execution.instrumentation.InstrumentationState
import graphql.execution.instrumentation.SimplePerformantInstrumentation
import graphql.execution.instrumentation.parameters.InstrumentationExecuteOperationParameters
import graphql.execution.instrumentation.parameters.InstrumentationFieldFetchParameters
import graphql.language.Field
import graphql.language.FragmentDefinition
import graphql.language.FragmentSpread
import graphql.language.InlineFragment
import graphql.language.IntValue
import graphql.language.OperationDefinition
import graphql.language.Selection
import graphql.language.SelectionSet
import graphql.language.StringValue
import graphql.language.VariableReference
import graphql.schema.GraphQLFieldDefinition
import graphql.schema.GraphQLList
import graphql.schema.GraphQLNonNull
import graphql.schema.GraphQLObjectType
import graphql.schema.GraphQLType
import org.moqui.context.ExecutionContext
import org.moqui.gql.policy.ThrottleGate
import org.moqui.gql.search.SearchQueryParser

/**
 * Pre-execution query governor (C4, decision 8). Runs in beginExecuteOperation — after parse/validate,
 * before any data fetching — so a rejected query NEVER touches the DB. Walks the operation once with
 * coerced variables and enforces, with stable agent-actionable error codes (extensions.code):
 *   DEPTH_EXCEEDED · COST_EXCEEDED · FIRST_REQUIRED · FIRST_TOO_LARGE · FIELD_NOT_FILTERABLE ·
 *   OPERATOR_NOT_ALLOWED · BATCH_LIMIT_EXCEEDED · COMPLEXITY_EXCEEDED
 * Depth counts entity (node) levels, skipping Relay plumbing (Connection/Edge/PageInfo). Cost mirrors
 * the CostModel: list fan-out multiplies (first * (1 + childCost)), service-backed fields are a fixed
 * high cost, unindexed declared filters add a penalty. Fan-out is threaded down so a service-backed
 * field under a wide list trips the batch-key cap. All violations are collected and thrown together.
 * Not @CompileStatic — AST/closure navigation is cleaner dynamic; runs once per request.
 */
class GovernorInstrumentation extends SimplePerformantInstrumentation {
    private final ExecutionContext ec
    private final BuiltSchema built
    private final SchemaArtifact art
    private final IndexClassifier indexClassifier
    private final SearchQueryParser searchParser = new SearchQueryParser()
    final int maxDepth, maxCost, maxFirst, serviceBatchKeyLimit, unindexedFilterPenalty, serviceFixedCost
    final int aggregateFieldCost
    private final long wallClockBudgetMs
    /** OC211: the most selections the cost walk visits before it refuses the query (COMPLEXITY_EXCEEDED, at once). */
    final int maxWalkSteps
    private final long deadlineNanos
    private final int bucketSize, restoreRate
    /** Throttle bucket key — the API-key id for the public realm, ec.user.userId for the session realm.
     *  Set explicitly by the engine so anonymous public API-key requests each get a PER-KEY bucket rather
     *  than collapsing into one shared "anonymous" bucket (which would let one key throttle all callers,
     *  and defeat per-key rate limits). Null falls back to ec.user.userId/anonymous. */
    private final String callerKey
    /** Static cost estimate computed during the pre-execution walk; read by the engine for extensions.cost. */
    volatile long estimatedCost = 0L
    /** Live throttle decision (per-caller bucket) computed during the walk; read by the engine for throttleStatus. */
    volatile ThrottleGate.Decision throttleDecision = null
    private static final long COST_CEILING = 100_000_000L

    GovernorInstrumentation(ExecutionContext ec, BuiltSchema built, Map<String, Integer> cfg) {
        this(ec, built, cfg, null)
    }

    GovernorInstrumentation(ExecutionContext ec, BuiltSchema built, Map<String, Integer> cfg, String callerKey) {
        this.ec = ec; this.built = built; this.art = built.artifact
        this.callerKey = callerKey
        this.indexClassifier = new IndexClassifier(ec)
        this.maxDepth = cfg.maxDepth; this.maxCost = cfg.maxCost; this.maxFirst = cfg.maxFirst
        this.serviceBatchKeyLimit = cfg.serviceBatchKeyLimit
        this.unindexedFilterPenalty = cfg.unindexedFilterPenalty; this.serviceFixedCost = cfg.serviceFixedCost
        this.aggregateFieldCost = (cfg.aggregateFieldCost != null ? cfg.aggregateFieldCost : 5)
        this.wallClockBudgetMs = (cfg.wallClockBudgetMs != null ? cfg.wallClockBudgetMs : 30000)
        this.maxWalkSteps = (cfg.maxWalkSteps != null ? cfg.maxWalkSteps : 50000)
        this.bucketSize = (cfg.bucketSize != null ? cfg.bucketSize : maxCost)
        this.restoreRate = (cfg.restoreRate != null ? cfg.restoreRate : 50)
        // per-request deadline (instance is built per request); System.nanoTime is fine in component code
        this.deadlineNanos = System.nanoTime() + wallClockBudgetMs * 1_000_000L
    }

    /** Runtime backstop: abort mid-fetch if the request blows its wall-clock budget (a query that
     *  passed the static gate but still runs long). Pairs with the per-request JTA transaction timeout. */
    @Override
    InstrumentationContext<Object> beginFieldFetch(InstrumentationFieldFetchParameters params, InstrumentationState state) {
        if (System.nanoTime() > deadlineNanos)
            throw new AbortExecutionException([(GraphQLError) err(
                    "request exceeded wall-clock budget of " + wallClockBudgetMs + "ms", "DEADLINE_EXCEEDED",
                    [maxMillis: (Object) wallClockBudgetMs])])
        return super.beginFieldFetch(params, state)
    }

    @Override
    InstrumentationContext<ExecutionResult> beginExecuteOperation(
            InstrumentationExecuteOperationParameters params, InstrumentationState state) {
        GraphQLExecutionContext gqlCtx = params.getExecutionContext()
        OperationDefinition op = gqlCtx.getOperationDefinition()
        if (op == null || op.getOperation() != OperationDefinition.Operation.QUERY) {
            return super.beginExecuteOperation(params, state)   // reads only; mutations/subscriptions out of scope
        }
        Walk w = new Walk(vars: gqlCtx.getCoercedVariables().toMap(), frags: gqlCtx.getFragmentsByName())
        this.currentVars = w.vars
        long cost = w.cost(op.getSelectionSet(), built.schema.getQueryType(), 0, 1L)
        this.estimatedCost = cost

        if (w.maxDepthSeen > maxDepth)
            w.errors.add(err("query depth " + w.maxDepthSeen + " exceeds max " + maxDepth, "DEPTH_EXCEEDED",
                    [depth: w.maxDepthSeen, maxDepth: maxDepth]))
        if (cost > maxCost)
            w.errors.add(err("query cost " + cost + " exceeds max " + maxCost, "COST_EXCEEDED",
                    [estimatedCost: cost, maxCost: maxCost]))

        // throttle is the LAST gate: debit the per-caller bucket only if the query would otherwise execute
        boolean willExecute = w.errors.isEmpty()
        String effectiveCallerKey = (this.callerKey != null && !this.callerKey.isEmpty()) ? this.callerKey : (ec.user?.userId ?: "anonymous")
        ThrottleGate.Decision td = ThrottleGate.check(ec, effectiveCallerKey, cost, bucketSize, restoreRate, willExecute)
        this.throttleDecision = td
        if (willExecute && !td.allowed)
            w.errors.add(err("throttled: query cost " + cost + " exceeds available " + (long) td.currentlyAvailable +
                    " (max " + bucketSize + ", restore " + restoreRate + "/s)", "THROTTLED",
                    [cost: cost, currentlyAvailable: (long) td.currentlyAvailable, maximumAvailable: bucketSize, restoreRate: restoreRate]))

        if (!w.errors.isEmpty()) throw new AbortExecutionException(w.errors)
        return super.beginExecuteOperation(params, state)
    }

    /** Per-request walk state + the recursive cost/limit evaluator. */
    private class Walk {
        Map<String, Object> vars
        Map<String, FragmentDefinition> frags
        List<GraphQLError> errors = new ArrayList<>()
        int maxDepthSeen = 0
        int steps = 0
        /** OC211: a fragment's cost by (fragment, type, depth, fan-out). Those four decide everything its walk computes
         *  (cost, depth reached, the batch-limit check), so a spread seen again reuses the answer instead of walking the
         *  fragment again: an acyclic doubling chain then costs steps linear in its length, not 2^n. */
        private final Map<String, Long> fragmentCosts = new HashMap<>()

        /** OC211: count one visited selection; past maxWalkSteps the query is refused here, mid-walk, so no document can
         *  hold a request thread in the walk (the wall-clock deadline is checked only once fields are fetched). */
        private void step() {
            if (++steps > maxWalkSteps) throw new AbortExecutionException([err(
                    "query is too complex to cost: its walk exceeded " + maxWalkSteps + " steps", "COMPLEXITY_EXCEEDED",
                    [maxSteps: (Object) maxWalkSteps])])
        }

        /** Cost of a selection under `type`; `depth` = entity nesting so far, `fanout` = product of
         *  enclosing list `first`s (the service-backed blast radius). Records violations into errors. */
        long cost(SelectionSet sel, GraphQLObjectType type, int depth, long fanout) {
            if (sel == null || type == null) return 0L
            long total = 0L
            for (Selection s in sel.getSelections()) {
                step()
                if (s instanceof Field) {
                    total = sat(total + fieldCost((Field) s, type, depth, fanout))
                } else if (s instanceof InlineFragment) {
                    InlineFragment inf = (InlineFragment) s
                    GraphQLObjectType ft = fragType(inf.getTypeCondition()?.getName(), type)
                    total = sat(total + cost(inf.getSelectionSet(), ft, depth, fanout))
                } else if (s instanceof FragmentSpread) {
                    FragmentDefinition fd = frags?.get(((FragmentSpread) s).getName())
                    if (fd != null) {
                        GraphQLObjectType ft = fragType(fd.getTypeCondition()?.getName(), type)
                        String key = fd.getName() + "|" + ft?.getName() + "|" + depth + "|" + fanout
                        Long c = fragmentCosts.get(key)
                        if (c == null) { c = cost(fd.getSelectionSet(), ft, depth, fanout); fragmentCosts.put(key, c) }
                        total = sat(total + c)
                    }
                }
            }
            return total
        }

        private long fieldCost(Field field, GraphQLObjectType parentType, int depth, long fanout) {
            GraphQLFieldDefinition fd = parentType.getFieldDefinition(field.getName())
            if (fd == null) return 0L
            boolean atRoot = "Query".equals(parentType.getName())
            GraphQLType named = unwrapAll(fd.getType())
            String typeName = (named instanceof GraphQLObjectType) ? ((GraphQLObjectType) named).getName() : null

            // ---- service-backed root (decision 12 at root level): fixed high cost, opaque to analysis.
            //   No production schema user after #35 retired inventoryLevels; the branch is kept for any
            //   future service root. (The inventory-key pair cap was removed with that root.) ----
            GqlRootQuery rootQ = atRoot ? art.rootQueries.get(field.getName()) : null
            if (rootQ != null && rootQ.serviceBacked) {
                // DAR-BE-098: a paged service root is held to the list roots' search keys and page size.
                if (!rootQ.searchKeys.isEmpty()) validateQuery(field, rootQ)
                if (rootQ.args.any { it.name == "first" }) checkTooLarge(field, intArg(field, "first"), null)
                long child = (named instanceof GraphQLObjectType) ? cost(nodeSelOrSelf(field), (GraphQLObjectType) named, depth + 1, fanout) : 0L
                bumpDepth(depth + 1)
                return sat((long) serviceFixedCost + child)
            }

            // ---- aggregate field (decision 12): a lazy LATERAL sub-select, not a free scalar ----
            GqlField gf = (!atRoot) ? art.types.get(parentType.getName())?.fields?.get(field.getName()) : null
            if (gf != null && gf.isAggregate()) return (long) aggregateFieldCost

            // ---- service-backed scalar/object field (decision 12) ----
            if (gf != null && gf.isServiceBacked()) {
                if (fanout > serviceBatchKeyLimit) errors.add(err(
                        "service-backed field '" + field.getName() + "' would resolve " + fanout + " keys; exceeds batch limit " + serviceBatchKeyLimit,
                        "BATCH_LIMIT_EXCEEDED", [field: field.getName(), keys: fanout, limit: serviceBatchKeyLimit]))
                return (long) serviceFixedCost
            }

            // ---- connection field (Relay): requires first/last; multiplies fan-out ----
            if (typeName != null && typeName.endsWith("Connection")) {
                Integer first = intArg(field, "first"), last = intArg(field, "last")
                if (first == null && last == null) errors.add(err(
                        "connection field '" + field.getName() + "' requires 'first:' or 'last:' (1.." + maxFirst + ")",
                        "FIRST_REQUIRED", [field: field.getName(), maxFirst: maxFirst]))
                checkTooLarge(field, first, last)
                int eff = clampFirst(first != null ? first : last)
                if (atRoot) validateQuery(field, rootQ)
                GraphQLObjectType nodeType = nodeType((GraphQLObjectType) named)
                long child = nodeType != null ? cost(nodeSelections(field), nodeType, depth + 1, sat(fanout * eff)) : 0L
                bumpDepth(depth + 1)
                long c = sat((long) eff * (1L + child))
                if (atRoot && rootQ != null) c = sat(c + unindexedPenalty(field, rootQ))
                return c
            }

            // ---- embedded edge (DAR-BE-098): already in memory, read from the parent row; no fan-out ----
            GqlEdge embedded = (!atRoot) ? art.types.get(parentType.getName())?.edges?.get(field.getName()) : null
            if (embedded != null && embedded.isEmbedded()) {
                long child = (named instanceof GraphQLObjectType) ? cost(field.getSelectionSet(), (GraphQLObjectType) named, depth + 1, fanout) : 0L
                bumpDepth(depth + 1)
                return sat(1L + child)
            }

            // ---- plain bounded list ([T!]!): optional first (has a default), still capped ----
            if (isListType(fd.getType()) && (named instanceof GraphQLObjectType)) {
                Integer first = intArg(field, "first")
                checkTooLarge(field, first, null)
                Integer dflt = (!atRoot) ? art.types.get(parentType.getName())?.edges?.get(field.getName())?.firstDefault : null
                int eff = clampFirst(first != null ? first : dflt)
                long child = cost(field.getSelectionSet(), (GraphQLObjectType) named, depth + 1, sat(fanout * eff))
                bumpDepth(depth + 1)
                return sat((long) eff * (1L + child))
            }

            // ---- single object (by-pk root, single edge, by-identification) ----
            if (named instanceof GraphQLObjectType) {
                long child = cost(field.getSelectionSet(), (GraphQLObjectType) named, depth + 1, fanout)
                bumpDepth(depth + 1)
                return sat(1L + child)
            }

            // ---- scalar leaf ----
            return 1L
        }

        /** Apply a root connection's query: validation (declared keys/ops) — pre-execution. */
        private void validateQuery(Field field, GqlRootQuery rootQ) {
            if (rootQ == null) return
            String q = strArg(field, "query")
            if (q == null || q.trim().isEmpty()) return
            try {
                searchParser.parse(q, rootQ)
            } catch (GqlValidationException e) {
                errors.add(err(e.getMessage(), e.code, e.ext ?: [:]))
            }
        }

        /** Unindexed declared filters add a cost penalty (config: unindexedFilterPenalty). */
        private long unindexedPenalty(Field field, GqlRootQuery rootQ) {
            String q = strArg(field, "query")
            if (q == null || q.trim().isEmpty()) return 0L
            String entityName = rootQ.entityName ?: art.types.get(rootQ.targetType)?.entityName
            if (entityName == null) return 0L
            long penalty = 0L
            List<?> terms
            try { terms = searchParser.parse(q, rootQ) } catch (Exception ignored) { return 0L }
            for (def t in terms) {
                String ef = art.types.get(rootQ.targetType)?.fields?.get(t.key)?.entityField ?: t.key
                if (!indexClassifier.isIndexed(entityName, ef)) penalty = sat(penalty + unindexedFilterPenalty)
            }
            return penalty
        }

        private void checkTooLarge(Field field, Integer first, Integer last) {
            if ((first != null && first > maxFirst) || (last != null && last > maxFirst)) {
                int bad = (first != null && first > maxFirst) ? first : last
                errors.add(err("'first: " + bad + "' on '" + field.getName() + "' exceeds maxFirst " + maxFirst,
                        "FIRST_TOO_LARGE", [field: field.getName(), maxFirst: maxFirst]))
            }
        }

        private void bumpDepth(int d) { if (d > maxDepthSeen) maxDepthSeen = d }

        /** OC243: every node selection a connection field reaches, joined into one set: under every edges and every node
         *  (any alias; same-name copies merge at execution and aliased copies each run, so all of them are costed), through
         *  inline and named fragments on the connection and on the edge. A named fragment is expanded once per level. */
        private SelectionSet nodeSelections(Field connField) {
            List<Selection> out = new ArrayList<>()
            for (Field edges in fieldsNamed(connField.getSelectionSet(), "edges", new HashSet<String>()))
                for (Field node in fieldsNamed(edges.getSelectionSet(), "node", new HashSet<String>()))
                    if (node.getSelectionSet() != null) out.addAll(node.getSelectionSet().getSelections())
            return out.isEmpty() ? null : SelectionSet.newSelectionSet(out).build()
        }

        private List<Field> fieldsNamed(SelectionSet sel, String name, Set<String> seenFragments) {
            List<Field> out = new ArrayList<>()
            if (sel == null) return out
            for (Selection s in sel.getSelections()) {
                step()
                if (s instanceof Field) {
                    if (name.equals(((Field) s).getName())) out.add((Field) s)
                } else if (s instanceof InlineFragment) {
                    out.addAll(fieldsNamed(((InlineFragment) s).getSelectionSet(), name, seenFragments))
                } else if (s instanceof FragmentSpread) {
                    FragmentDefinition fd = frags?.get(((FragmentSpread) s).getName())
                    if (fd != null && seenFragments.add(fd.getName())) out.addAll(fieldsNamed(fd.getSelectionSet(), name, seenFragments))
                }
            }
            return out
        }

        private GraphQLObjectType fragType(String name, GraphQLObjectType fallback) {
            if (name == null) return fallback
            def t = built.schema.getType(name)
            return (t instanceof GraphQLObjectType) ? (GraphQLObjectType) t : fallback
        }
    }

    // ---- AST/type helpers ----
    private static SelectionSet nodeSelOrSelf(Field f) { return f.getSelectionSet() }

    private GraphQLObjectType nodeType(GraphQLObjectType connType) {
        GraphQLFieldDefinition edges = connType.getFieldDefinition("edges")
        if (edges == null) return null
        GraphQLType edgeT = unwrapAll(edges.getType())
        if (!(edgeT instanceof GraphQLObjectType)) return null
        GraphQLFieldDefinition node = ((GraphQLObjectType) edgeT).getFieldDefinition("node")
        if (node == null) return null
        GraphQLType nt = unwrapAll(node.getType())
        return (nt instanceof GraphQLObjectType) ? (GraphQLObjectType) nt : null
    }

    private static GraphQLType unwrapAll(GraphQLType t) {
        GraphQLType cur = t
        while (cur instanceof GraphQLNonNull || cur instanceof GraphQLList) {
            cur = (cur instanceof GraphQLNonNull) ? ((GraphQLNonNull) cur).getWrappedType() : ((GraphQLList) cur).getWrappedType()
        }
        return cur
    }
    private static boolean isListType(GraphQLType t) {
        GraphQLType cur = t
        while (cur instanceof GraphQLNonNull || cur instanceof GraphQLList) {
            if (cur instanceof GraphQLList) return true
            cur = ((GraphQLNonNull) cur).getWrappedType()
        }
        return false
    }

    private Integer intArg(Field field, String name) {
        def a = field.getArguments().find { it.getName() == name }
        if (a == null) return null
        def v = a.getValue()
        if (v instanceof IntValue) return ((IntValue) v).getValue().intValue()
        if (v instanceof VariableReference) { def cv = vars0(((VariableReference) v).getName()); return (cv instanceof Number) ? ((Number) cv).intValue() : null }
        return null
    }
    private String strArg(Field field, String name) {
        def a = field.getArguments().find { it.getName() == name }
        if (a == null) return null
        def v = a.getValue()
        if (v instanceof StringValue) return ((StringValue) v).getValue()
        if (v instanceof VariableReference) { def cv = vars0(((VariableReference) v).getName()); return cv != null ? cv.toString() : null }
        return null
    }

    // current-walk variables, stashed for the arg helpers (single-threaded per request)
    private Map<String, Object> currentVars
    private Object vars0(String n) { return currentVars != null ? currentVars.get(n) : null }

    private int clampFirst(Integer n) {
        int f = (n != null) ? n.intValue() : maxFirst
        if (f <= 0 || f > maxFirst) f = maxFirst
        return f
    }
    private static long sat(long v) { return v < 0L ? COST_CEILING : Math.min(v, COST_CEILING) }

    private static GraphQLError err(String message, String code, Map<String, Object> ext) {
        Map<String, Object> ex = new LinkedHashMap<>(); ex.put("code", code); if (ext != null) ex.putAll(ext)
        return GraphqlErrorBuilder.newError().message(message).extensions(ex).build()
    }
}
