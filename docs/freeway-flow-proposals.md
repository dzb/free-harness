# freeway-flow Enhancement Proposals

> Based on real-world usage in freeway-agent — a multi-stage AI diagnosis pipeline.
> All proposals aim for general-purpose utility, not agent-specific.

---

## 1. Type-safe task registration

**Problem**: `resolveTask` uses a string-based switch-case. Renaming a task
requires changes in two places; typos silently produce `null` → node skipped.

```java
// current: string coupling
spec.addActivity("market").task("@market");
case "market" -> (c, n) -> marketAnalyst.analyze(c);

// desired: class-based, auto-resolved from IoC container
spec.addActivity(MarketAnalyst.class);
// framework calls ctx.container().get(MarketAnalyst.class).analyze(ctx)
```

**Generality**: Every flow application has this pattern. A task is always a
piece of code that should be resolvable by name — using the class as the name
eliminates a whole class of bugs.

**Design considerations**:
- Task classes implement a marker interface (e.g. `FlowTask`) so the framework
  knows which method to call
- Name derivation: `MarketAnalyst` → `market_analyst` (configurable)
- Fallback to string-based `task("@name")` for lambdas

---

## 2. Conditional nodes

**Problem**: Optional steps force the user to build different graph variants,
or wrap the DAG definition in if/else.

```java
// current: manual wiring around optional nodes
if (enableAudit) {
    spec.addActivity("approve").task("@approve").linkAdd("audit");
    spec.addActivity("audit").task("@audit").linkAdd("done");
} else {
    spec.addActivity("approve").linkAdd("done"); // skip audit
}

// desired
spec.addActivity("audit").task("@audit").enabled(enableAudit).linkAdd("done");
spec.addActivity("approve").linkAdd("audit"); // when disabled, auto-skips to done
```

**Generality**: Optional steps (feature flags, debug modes, conditional
processing) exist in every production flow.

**Design considerations**:
- When `enabled(false)`, the node is removed from the graph at build time,
  and all incoming edges are rewired to the node's outgoing targets
- The `enabled()` parameter can be a boolean or a `Supplier<Boolean>` for
  runtime evaluation (though runtime would require a different mechanism)

---

## 3. Graph composition

**Problem**: Building light/medium/full variants requires copying the base
graph and manually appending extensions.

```java
// current: three separate graph builders with duplicated base
buildLightGraph()  { buildBase(); manager → pm; }
buildMediumGraph() { buildBase(); manager → bull0 → bear0 → pm; }
buildFullGraph()   { buildBase(); manager → bull0 → ... → plan → trader → risk → pm; }

// desired: base + extensions
var base = Graph.create("base", s -> {
    s.addStart("s").addActivity("collect").add("process").addEnd("e");
});
var light = base.extend("light", s -> s.after("process").add("pm"));
var full  = base.extend("full", s -> s.after("process").addDebate(3).after("debate").add("pm"));
```

**Generality**: Any application with "modes" — dry-run, quick-scan, full-audit
— benefits from composing graphs rather than duplicating them.

**Design considerations**:
- `Graph.extend(name, consumer)` creates a new graph sharing the base's nodes
- The extension consumer receives only the "frontier" nodes (those with no
  outgoing edges in the base), plus the ability to reference any base node
- Alternatively: a `GraphBuilder` that supports `insertAfter(nodeId, ...)`

---

## 4. Task lifecycle hooks

**Problem**: Every task repeats the same boilerplate: emit progress events,
wrap in try-catch, store result/error in FlowContext.

```java
// current: each task duplicates this pattern
void myTask(ctx) {
    emitStart();
    try {
        String result = doWork(ctx);
        ctx.put("my_task_result", result);
        emitDone();
    } catch (Exception e) {
        ctx.put("my_task_error", e.getMessage());
        emitError();
    }
}

// desired: framework provides defaults, tasks override only doWork()
class MyTask implements FlowTask {
    String node() { return "my_task"; }
    String execute(FlowContext ctx) { return doWork(ctx); }
    // onStart/onDone/onError have sensible defaults in FlowTask
}
```

**Generality**: Logging, metrics, progress tracking, and error handling are
universal concerns — every flow task needs them.

**Design considerations**:
- `FlowTask` interface with default methods for each lifecycle hook
- Default `onStart` logs at DEBUG; default `onDone` stores result under
  `{node}_result` in ctx; default `onError` logs at WARN + stores error
- SSE/progress emission can be plugged in via a `TaskListener` that the
  framework calls at each lifecycle event
- Backward compatible: tasks that don't implement `FlowTask` work as before

---

## Priority

| # | Feature | Impact | Effort |
|---|---------|--------|--------|
| 1 | Task lifecycle hooks | Eliminates ~15 lines of boilerplate per task | Medium |
| 2 | Conditional nodes | Eliminates if/else in graph building | Small |
| 3 | Type-safe task registration | Eliminates string coupling bugs | Medium |
| 4 | Graph composition | Eliminates graph duplication | Large |
