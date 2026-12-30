# MAL Compiler

Compiles MAL (Meter Analysis Language) expressions into `MalExpression` implementation classes at runtime using ANTLR4 parsing and Javassist bytecode generation.

## Compilation Workflow

```
MAL expression string
  → MALScriptParser.parse(expression)          [ANTLR4 lexer/parser → visitor]
  → MALExpressionModel.Expr (immutable AST)
  → MALClassGenerator.compileFromModel(name, ast)
      1. collectClosures(ast)          — pre-scan AST for closure arguments
      2. makeCompanionClass()          — one companion per closure, implements functional interface
                                         with closure body inlined directly in SAM method
      3. classPool.makeClass()         — create main class implementing MalExpression
      4. generateRunMethod()           — emit Java source for run(Map<String,SampleFamily>)
      5. toClass() companions first    — static initializer on main class references companion ctors
      6. ctClass.toClass(MalExpressionPackageHolder.class)  — load main class
  → MalExpression instance
```

The generated class implements `MalExpression`:
```java
SampleFamily run(Map<String, SampleFamily> samples)  // pure computation, no side effects
ExpressionMetadata metadata()                         // compile-time metadata from AST
```

## File Structure

```
oap-server/analyzer/meter-analyzer/
  src/main/antlr4/.../MALLexer.g4     — ANTLR4 lexer grammar
  src/main/antlr4/.../MALParser.g4    — ANTLR4 parser grammar

  src/main/java/.../compiler/
    MALScriptParser.java              — ANTLR4 facade: expression → AST
    MALExpressionModel.java           — Immutable AST model classes
    MALClassGenerator.java            — Public API + orchestration (compile, compileFilter, compileFromModel)
    MALExprCodegen.java               — Expression → Java source (variable-per-expression model)
    MALMethodChainCodegen.java        — Method chain codegen: built-in .method() + extension ::method() + args
    MALCounterCodegen.java            — Where a metric is read into the windows of its counter function
    MALMetadataExtractor.java         — Static AST analysis → ExpressionMetadata + metadata() source
    MALBytecodeHelper.java            — Javassist: class naming, debug output, LineNumberTable, LocalVariableTable
    MALClosureCodegen.java            — Companion class codegen: closure body inlined in SAM method
    ClosureKind.java                  — The closure kinds (tag, forEach, instance, decorate, filter, a rule file's filter):
                                        interface, SAM signature, parameters, what the closure's value gives back
    ClosureTypes.java                 — Static types of closure values (literals, labels, chains, locals, arithmetic)
    ClosureScope.java                 — What a closure body has declared: locals' types, def locals, built maps
    MALCallables.java                 — What a closure may call (DslCallables list), checked when the rule compiles
    MALLiterals.java                  — Number literals (a leading 0 octal) and quoted strings' escapes
    MALCodegenHelper.java             — Static utility methods and shared constants (SF, RUN_VAR, escapeJava)
    MalGeneratedSourceLines.java      — Statement lines of generated methods, for the LineNumberTable
    rt/
      MalExpressionPackageHolder.java — Class loading anchor (empty marker)
      MalRuntimeHelper.java           — Static helpers called by generated code (divReverse, regexMatch, Groovy
                                        arithmetic, ordering and +, label conversions; operands boxed with ($w));
                                        equality and truth are server-core's DslValues, called directly
      MalExtensionRegistry.java       — SPI registry for extension functions (namespace::method)

  src/main/java/.../spi/
    MalFunctionExtension.java         — SPI interface for extension namespaces
    MALContextFunction.java           — Annotation marking callable methods

  src/test/java/.../compiler/
    MALScriptParserTest.java          — parser
    MALClassGeneratorTest.java        — generator: compiling, sources, bytecode attributes
    MALExtensionFunctionTest.java     — extension SPI
    MALClosureSemanticsTest.java      — what a compiled closure does when it runs, by topic
    MALRejectsSilentDropsTest.java    — input that does what it says or fails when it compiles
    MALMetadataExtractorTest.java     — the metadata an expression's calls set
    MALCallablesGuideTest.java        — the callable list against the MAL documentation
```

## Package & Class Naming

All v2 classes live under `org.apache.skywalking.oap.meter.analyzer.v2.*` to avoid FQCN conflicts with the v1 (Groovy) classes.

| Component | Package / Name |
|-----------|---------------|
| Parser/Model/Generator | `org.apache.skywalking.oap.meter.analyzer.v2.compiler` |
| Generated classes | `org.apache.skywalking.oap.meter.analyzer.v2.compiler.rt.{yamlName}_L{lineNo}_{ruleName}` |
| Companion classes | `org.apache.skywalking.oap.meter.analyzer.v2.compiler.rt.{yamlName}_L{lineNo}_{ruleName}$_{closureField}` |
| Filter classes | `org.apache.skywalking.oap.meter.analyzer.v2.compiler.rt.{yamlName}_L{lineNo}_filter` |
| Package holder | `org.apache.skywalking.oap.meter.analyzer.v2.compiler.rt.MalExpressionPackageHolder` |
| Runtime helper | `org.apache.skywalking.oap.meter.analyzer.v2.compiler.rt.MalRuntimeHelper` |
| Extension registry | `org.apache.skywalking.oap.meter.analyzer.v2.compiler.rt.MalExtensionRegistry` |
| Extension SPI | `org.apache.skywalking.oap.meter.analyzer.v2.spi.MalFunctionExtension` |
| Extension annotation | `org.apache.skywalking.oap.meter.analyzer.v2.spi.MALContextFunction` |
| Functional interface | `org.apache.skywalking.oap.meter.analyzer.v2.dsl.MalExpression` |

Class names are built from `yamlSource` (file name + line number) and `classNameHint` (rule name or `filter`).
Example: `otel_rules_vm_L25_cpu_total_percentage` (expression), `meter_analyzer_config_gateway_service_L33_filter` (filter). The stem is the rule file's catalog-qualified path, sanitised and with the extension dropped, so two catalogs holding a `vm.yaml` stay distinct.
Falls back to `MalExpr_<N>` (global counter) when no hint is set.

## Extension Function SPI (`namespace::method()`)

MAL supports custom extension functions via the `namespace::method()` syntax. Extensions are discovered
at startup via `java.util.ServiceLoader`.

### Syntax

```
metric.sum(['svc']).genai::estimateCost()
metric.test::scale(2.0)
```

The `::` separator distinguishes extension calls from built-in `SampleFamily` methods. The namespace
avoids global method name conflicts — method names only need to be unique within their namespace.

### Implementing an Extension

1. Create a class implementing `MalFunctionExtension` with **static** `@MALContextFunction` methods:

```java
public class MyExtension implements MalFunctionExtension {
    @Override
    public String name() { return "myext"; }

    @MALContextFunction
    public static SampleFamily transform(SampleFamily sf, double factor) {
        return sf.multiply(Double.valueOf(factor));
    }

    @MALContextFunction
    public static SampleFamily filterTag(SampleFamily sf, String key, String value) {
        return sf.tagEqual(key, value);
    }
}
```

2. Register via SPI file `META-INF/services/org.apache.skywalking.oap.meter.analyzer.v2.spi.MalFunctionExtension`:
```
com.example.MyExtension
```

3. Use in MAL scripts: `.myext::transform(2.0)`, `.myext::filterTag("env", "prod")`

### Method Requirements

- Methods **must** be `static` (non-static methods throw `IllegalArgumentException` at startup)
- First parameter **must** be `SampleFamily` (auto-bound to the current chain value)
- Return type **must** be `SampleFamily`
- Additional parameters are matched from MAL arguments by type:

| Java Type | MAL Argument |
|-----------|-------------|
| `String` | String literal: `"value"` |
| `double` / `int` | Number literal: `2.0`, `100` |
| `List<String>` | String list: `["tag1", "tag2"]` |

### Compile-Time Validation

The compiler validates at expression compilation time:
- Namespace exists in registry
- Method exists in that namespace
- Argument count matches (excluding the implicit `SampleFamily` first param)
- Argument types are compatible with the method signature

### Generated Code

The compiler generates direct static method calls — no reflection or registry dispatch at runtime.
Each metric gets its own named variable (e.g. `_metric`).

For `metric.sum(['svc']).myext::transform(2.0)`:
```java
SampleFamily _metric = ((SF) samples.getOrDefault("metric", SF.EMPTY));
_metric = _metric.sum(java.util.Arrays.asList(new String[]{"svc"}));
_metric = com.example.MyExtension.transform(_metric, 2.0);
```

For zero-arg extensions like `metric.myext::noop()`:
```java
SampleFamily _metric = ((SF) samples.getOrDefault("metric", SF.EMPTY));
_metric = com.example.MyExtension.noop(_metric);
```

## Javassist Constraints

- **No anonymous inner classes**: Javassist cannot compile `new Consumer() { ... }` or `new Function() { ... }` in method bodies.
- **No lambda expressions**: Javassist has no lambda support.
- **Closure approach**: Each closure becomes a companion class (e.g., `MainClass$_tag`) that directly implements the functional interface. The closure body is inlined in the SAM method. The main class holds a `public static final` field for each closure, initialized in a `static {}` block via `new CompanionClass()`. No reflection or `LambdaMetafactory` at runtime. One extra `.class` file is produced per closure.
- **Inner class notation**: Use `$` not `.` for nested classes (e.g., `SampleFamilyFunctions$TagFunction`).
- **`isPresent()`/`get()` instead of `ifPresent()`**: `ifPresent(Consumer)` would require an anonymous class. Use `Optional.isPresent()` + `Optional.get()` pattern.
- **Closure interface dispatch** (`ClosureKind`): Different closure call sites use different functional interfaces:
  - `tag({ ... })`, and any other call taking a closure but those below → `SampleFamilyFunctions$TagFunction`
  - `forEach(closure)` → `SampleFamilyFunctions$ForEachFunction`
  - `instance(closure)` → `SampleFamilyFunctions$PropertiesExtractor`
  - `decorate(closure)` → `SampleFamilyFunctions$DecorateFunction`
  - `filter(closure)` → `SampleFamilyFunctions$SampleFilter`; a rule file's `filter:` compiles into its own `MalFilter`
- **v2 package isolation**: All v2 classes are under `*.v2.*` packages, so there are no FQCN conflicts with the v1 Groovy module.

## Code Generation Model

Uses **variable-per-expression**: each metric gets its own named variable (`_metricName`).
Chain calls reassign to the same variable. Binary operations combine variables directly.
No shared mutable variable, no save/restore.

### Simple expression

**Input**: `instance_jvm_cpu.sum(['service', 'instance'])`

**Generated `run()` method**:
```java
public SampleFamily run(java.util.Map samples) {
  SampleFamily _instance_jvm_cpu = ((SampleFamily) samples.getOrDefault("instance_jvm_cpu", SampleFamily.EMPTY));
  _instance_jvm_cpu = _instance_jvm_cpu.sum(java.util.Arrays.asList(new String[]{"service", "instance"}));
  return _instance_jvm_cpu;
}
```

### Binary expression

**Input**: `metric1.sum(['svc']) + metric2.avg(['svc'])`

```java
public SampleFamily run(java.util.Map samples) {
  SampleFamily _metric1 = ((SampleFamily) samples.getOrDefault("metric1", SampleFamily.EMPTY));
  _metric1 = _metric1.sum(java.util.Arrays.asList(new String[]{"svc"}));
  SampleFamily _metric2 = ((SampleFamily) samples.getOrDefault("metric2", SampleFamily.EMPTY));
  _metric2 = _metric2.avg(java.util.Arrays.asList(new String[]{"svc"}));
  _metric1 = _metric1.plus(_metric2);
  return _metric1;
}
```

### Extension function

**Input**: `metric.sum(['svc']).test::scale(2.0)`

```java
public SampleFamily run(java.util.Map samples) {
  SampleFamily _metric = ((SampleFamily) samples.getOrDefault("metric", SampleFamily.EMPTY));
  _metric = _metric.sum(java.util.Arrays.asList(new String[]{"svc"}));
  _metric = TestMalExtension.scale(_metric, 2.0);
  return _metric;
}
```

### Counter functions

**Input**: `metric.tagEqual('k', 'v').sum(['svc']).rate('PT1M')`

```java
public final SeriesWindows windows1 = new SeriesWindows(new CounterFunction[]{CounterFunction.rate("PT1M")});

public SampleFamily run(java.util.Map samples) {
  SampleFamily _metric = ((SampleFamily) samples.getOrDefault("metric", SampleFamily.EMPTY));
  _metric = _metric.tagEqual(new String[]{"k", "v"});
  _metric = _metric.readWindows(this.windows1);
  _metric = _metric.sum(java.util.Arrays.asList(new String[]{"svc"}));
  _metric = _metric.applyCounterFunction();
  return _metric;
}
```

Only a series as received is a counter, a sum of counters is not: it falls when one of them ends. So a counter function is
applied to the received series although it is written after the steps:

- `readWindows` stores each received series (`SeriesKey`: name and labels before any step) in its own window and gives the sample two
  values, the one now and the one at the start of the range (`CounterValue`). Every step runs on both, and
  `applyCounterFunction` takes the difference.
- `MALCounterCodegen` decides where: after the leading label steps, so the windows hold no series the rule drops, and
  before the first step that needs a value. Each metric that goes into a counter call has windows of its own, as instance
  fields. No other rule, call or older version of the rule can write into them.
- `count` and extension functions return new series, which get windows after them. Chained functions are all applied when the
  window is read. No inner result older than the last one used is calculated again, because the values that told whether it
  had one can be dropped already.
- A sample without an older value has `missing` set and the value 0, which no step changes. `Analyzer` does not store it.
- A series that is lower than its older value restarted. It is left out, and every value it would be in has `seriesLeftOut`
  set, through all later steps. A sum goes on without the series, but a ratio, product or difference has a result only when neither
  side has left out one (`Arithmetic.isMissing`). Do not compare which series the sides have left out: optional labels and a
  sender that lost only some of its series make different growth look the same.
- A new series in a known group was 0 in every earlier push of the group. Its window gets a 0 at each time that any known series
  of the group has (`EarlierPushes`), before the group is calculated (`CounterValue.calculate`), and is like any other window
  from then on. So a result must be the same as if the sender had sent these zeros. Don't take the times from one of the known
  series, which one would depend on the order, and don't treat a new series in a special way in a later step. A function before the
  aggregation has no group and leaves the first value out.
- The first push of a group can have several times. A series is new there when it starts at the second value of another one or
  later (`EarlierPushes.isNew`). An older time alone doesn't make it new: the senders in one push can have different times, and an
  old counter that counts from 0 is a huge peak.
- A step that builds a new `Sample` has to use `toBuilder()`, `withLabels` or `newValue`, or it loses the received series
  and the older value.
- `CounterWindow` is used only by Java code that calls `SampleFamily.rate()`, `increase()` or `irate()` directly.

### Closure

**Input**: `metric.tag({ tags -> tags['k'] = 'v' })`

Two classes are generated (e.g., `vm_L5_my_metric` when `yamlSource=vm.yaml:5`):

Main class `vm_L5_my_metric`:
- `public static final TagFunction _tag;`
- `static { _tag = new vm_L5_my_metric$_tag(); }`
- `run()` body: `_metric = _metric.tag(_tag);`

Companion class `vm_L5_my_metric$_tag implements TagFunction`:
- `public Object apply(Object _raw) { java.util.Map tags = (java.util.Map) _raw; tags.put("k", ($w) ("v")); return tags; }`

A closure ending with a map gives that map, as Groovy's `tag` takes it: `metric.tag({ tags -> ['k': tags.v] })` returns
`MalRuntimeHelper.tagResult(($w) (MalRuntimeHelper.mapOf(new Object[]{"k", ($w) (((String) tags.get("v")))})), tags)`,
the map with its values written as label strings (the labels when the value is no map).

## ExpressionMetadata (replaces ExpressionParsingContext)

Metadata is extracted statically from the AST at compile time by `MALMetadataExtractor.extractMetadata()`. No ThreadLocal, no dry-run execution. The `Analyzer` calls `expression.metadata()` to get sample names, scope type, aggregation labels, downsampling, histogram/percentile info.

## Debug Output

When `SW_DYNAMIC_CLASS_ENGINE_DEBUG=true` environment variable is set, generated `.class` files are written to disk for inspection. Each `.class` is paired with a `<ClassName>.java` generated source file — the verbatim Java source the codegen fed Javassist:

```
{skywalking}/mal-rt/
  *.class          — Main MalExpression class per expression
  *.java           — Javassist compile input (synthetic; for IDE source-attach)
  *$_tag.class     — Companion class per closure (one per tag/forEach/instance/decorate call)
  *$_tag.java      — Companion compile input, one per companion class
```

**One rule, N class files.** Javassist cannot emit lambdas or anonymous inner classes, so every
closure becomes its own class, and the JVM allows exactly one `SourceFile` per class. A rule with
two closures produces three class files, each needing its own file name and its own line numbering.
That is why the YAML line and the generated-class line cannot be one number — their cardinality
differs (one YAML anchor to N generated files; a file-level `filter:` maps the other way, one class
shared by every rule in the document). `org.apache.skywalking.oap.server.core.dsl.DslSourceRef` is the shared structure holding both, one
instance per generated file.

Companions carry a **single** `LineNumberTable` entry pointing at their SAM signature, not a
per-statement table. The per-statement scan in `addLineNumberTable` marks boundaries at stores to a
result slot; a closure body stores nothing there, so on the shipped rule set 96% of companions
would collapse to one entry anyway while the `forEach` ones over-count inside `if/else` chains.
Every MAL signature line — the companion's SAM, `run()` on the expression class, and `test()` on a
filter class — is found by searching that class's generated source file for the declaration
(`DslGeneratedFileWriter.lineOfMethod`). Editing a `wrap*Source` envelope therefore no longer
requires updating a constant in step with it. The three constants this replaced were
`COMPANION_SAM_LINE_IN_CLASS`, `10 + closures + injection` for `run()`, and a bare `9` for the
filter; the last of those was never read back by any test, so an envelope edit shifted every filter
frame silently. `MalCompanionSourceTest`, `MalLineAttributionTest` and `MalFilterLineAttributionTest`
now pin the resulting entries against the written `.java`.

An unresolved signature emits NO table rather than a wrong one: `addLineNumberTable` returns early
on a non-positive signature line, because statement lines are counted forward from it and
`-1 + n - 1` turns positive from the third statement on, which would slip past the per-entry
bounds check.

The `.java` generated source file exists so IDE source-attach renders the actual codegen input directly without relying on FernFlower / a decompiler. Javassist-emitted bytecode often confuses decompilers (no `goto` consolidation, slot reuse with mixed types, debug-injected `if (gate.isGateOn()) { ... }` chains), and FernFlower frequently bails to "compiled code" stubs. The source-attach path always works and shows the EXACT code Javassist compiled — gate fields, probe call sites, closure dispatch, the lot.

When `SW_DSL_DEBUGGING_INJECTION_ENABLED=true` is also set, the codegen emits the per-rule `GateHolder debug` field plus `MALDebug.captureXxx(...)` probe sites at every chain stage. Both `.class` and `.java` reflect the with-debug shape. The two env vars are independent: `SW_DYNAMIC_CLASS_ENGINE_DEBUG` controls disk dump; `SW_DSL_DEBUGGING_INJECTION_ENABLED` controls codegen branch.

This is the same env variable used by OAL. Useful for debugging code generation issues or comparing V1 vs V2 output. In tests, use `setClassOutputDir(dir)` instead.

## MAL Input Data Mock Principles

MAL test data lives in `.data.yaml` companion files alongside rule YAML files under `oap-server/analyzer/dsl-scripts-test/src/test/resources/scripts/mal/`. Each `.data.yaml` has two sections: `input` (mock samples) and `expected` (v1-verified output assertions).

### Input Section Principles

1. **Every metric referenced in rule expressions must have samples** — missing metrics produce EMPTY results (hard test failure).
2. **Label variants for filters**: If a rule uses `tagEqual('cpu', 'cpu-total')`, the input must have samples with `cpu: cpu-total`. If another rule in the same file uses `tagNotEqual('cpu', 'cpu-total')`, there must also be samples with a different `cpu` value (e.g., `cpu: cpu0`).
3. **`host` label for `service(['host'])`**: Rules with `expSuffix: service(['host'], ...)` derive the service entity name from the `host` label. All input samples should include a `host` label so the entity service name is non-empty.
4. **Numeric YAML keys**: Some configs (e.g., zabbix `agent.yaml`) use numeric label keys like `1`, `2`. YAML parsers read these as `Integer`, not `String`. Test code must use `String.valueOf()` on both keys and values when building label maps.
5. **Auto-generation**: `MalInputDataGenerator` extracts metric names and label requirements from compiled expression metadata. Run `MalInputDataGeneratorTest` to generate `.data.yaml` files for new rules. It skips files that already exist — delete the `.data.yaml` to regenerate.

### Expected Section Principles

1. **v1 is the truth**: The expected data is auto-generated by running the v1 (Groovy) engine on the input data. v1 is production-verified, so its output is the ground truth.
2. **Non-empty output required**: If v1 produces EMPTY, the input data has a bug. Fix the input, not skip the test.
3. **Rich assertions**: Expected includes entities (scope, service, instance, endpoint, layer) and samples (labels, value). Not just `min_samples: 1`.
4. **Error markers**: `error: 'v1 not-success'` means v1 failed to execute the expression. Fix the input data so v1 succeeds.
5. **Re-generation**: Run `MalExpectedDataGeneratorTest` to update expected sections after input data changes.

### Directory Structure

| Directory | Source |
|-----------|--------|
| `test-meter-analyzer-config` | `oap-server/server-starter/.../meter-analyzer-config/` |
| `test-otel-rules` | `oap-server/server-starter/.../otel-rules/` |
| `test-envoy-metrics-rules` | `oap-server/server-starter/.../envoy-metrics-rules/` |
| `test-log-mal-rules` | `oap-server/server-starter/.../log-mal-rules/` |
| `test-telegraf-rules` | `oap-server/server-starter/.../telegraf-rules/` |
| `test-zabbix-rules` | `oap-server/server-starter/.../zabbix-rules/` |

### YAML Key Variants

| Key | Used by |
|-----|---------|
| `metricsRules` | Standard rule YAMLs (OTEL, meter-analyzer, envoy, log-mal, telegraf) |
| `metrics` | Zabbix `agent.yaml` (production ZabbixConfig maps `metrics` to `getMetricsRules()`) |

## Testing Framework (server-testing module)

Test utilities from `org.apache.skywalking.oap.server.testing.dsl`:

- `DslClassOutput.unitTestDir("mal")` — output dir for unit tests (`target/mal-generated-classes/`)
- `DslClassOutput.checkerTestDir(sourceFile)` — output dir for checker tests (`{baseName}.generated-classes/`)
- `MalRuleLoader.loadAllRules(Path, String[])` — loads all MAL rules with companion `.data.yaml`
- `MalRuleLoader.formatExp(expPrefix, expSuffix, exp)` — replicates production `MetricConvert.formatExp()`
- `MalMockDataBuilder.buildFromInput(Map, double)` — builds version-neutral `MalMockSample` from input
- `DslRuleLoader.findScriptsDir(String...)` — resolves scripts directory from candidates
- `DslRuleLoader.findRuleLine(String[], String, int)` — finds 1-based line number of rule in YAML

Used by `MalComparisonTest` and `MalFilterComparisonTest`.

## Dependencies

All within this module (grammar, compiler, and runtime are merged):
- ANTLR4 grammar → generates lexer/parser at build time
- `MalExpression`, `ExpressionMetadata`, `SampleFamily` — in `dsl` package of this module
- `javassist` — bytecode generation
