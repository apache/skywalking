# Meter System -- Analysis Metrics and Meters
Meter system is a metric streaming process system, which focus on processing and analyzing aggregated metrics data.
Metrics from OpenTelemetry, Zabbix, Prometheus, SkyWalking meter APIs, etc., are all statistics, so they are processed
by the meter system.

# Meter Analysis Language

The meter system provides a functional analysis language called MAL (Meter Analysis Language) that lets users analyze and
aggregate meter data in the OAP streaming system. The result of an expression can either be ingested by the agent analyzer,
or the OpenTelemetry/Prometheus analyzer.

## Language data type

In MAL, an expression or sub-expression can evaluate to one of the following two types:

 - **Sample family**:  A set of samples (metrics) containing a range of metrics whose names are identical.
 - **Scalar**: A simple numeric value that supports integer/long and floating/double.

## Sample family

A set of samples, which acts as the basic unit in MAL. For example:

```
instance_trace_count
```

The sample family above may contain the following samples which are provided by external modules, such as the agent analyzer:

```
instance_trace_count{region="us-west",az="az-1"} 100
instance_trace_count{region="us-east",az="az-3"} 20
instance_trace_count{region="asia-north",az="az-1"} 33
```

### Tag filter

MAL supports four type operations to filter samples in a sample family by tag:

 - tagEqual: Filter tags exactly equal to the string provided.
 - tagNotEqual: Filter tags not equal to the string provided.
 - tagMatch: Filter tags that regex-match the string provided.
 - tagNotMatch: Filter tags that do not regex-match the string provided.

For example, this filters all instance_trace_count samples for us-west and asia-north region and az-1 az:

```
instance_trace_count.tagMatch("region", "us-west|asia-north").tagEqual("az", "az-1")
```

### Value filter

MAL supports six type operations to filter samples in a sample family by value:

- valueEqual: Filter values exactly equal to the value provided.
- valueNotEqual: Filter values not equal to the value provided.
- valueGreater: Filter values greater than the value provided.
- valueGreaterEqual: Filter values greater than or equal to the value provided.
- valueLess: Filter values less than the value provided.
- valueLessEqual: Filter values less than or equal to the value provided.

For example, this filters all instance_trace_count samples for values >= 33:

```
instance_trace_count.valueGreaterEqual(33)
```

### Tag manipulator
MAL allows tag manipulators to change (i.e. add/delete/update) tags and their values.

#### K8s
MAL supports using the metadata of K8s to manipulate the tags and their values.
This feature requires authorizing the OAP Server to access K8s's `API Server`.

##### retagByK8sMeta
`retagByK8sMeta(newLabelName, K8sRetagType, existingLabelName, namespaceLabelName)`. Add a new tag to the sample family based on the value of an existing label. Provide several internal converting types, including
- K8sRetagType.Pod2Service

Add a tag to the sample using `service` as the key, `$serviceName.$namespace` as the value, and according to the given value of the tag key, which represents the name of a pod.

The pods and services are read from the Kubernetes API server in the background and cached, by the rules of
[how the Kubernetes metadata is read and cached](../setup/envoy/als_setting.md#how-the-kubernetes-metadata-is-read-and-cached),
with the `mal` cache time. A `retagByK8sMeta` first queues the reads of the pods of its samples not read yet, then waits
for them up to `core.default.malMetadataReadTimeout` (`SW_CORE_MAL_METADATA_READ_TIMEOUT`, 2000 milliseconds by default)
in all, however many pods it has. A sample whose pod is not read by then gets an empty service; the read goes on in the
background, so the next samples of the pod get the service. Keep the timeout under the sender's, such as the
5 seconds of the OpenTelemetry Collector's OTLP exporter, which sends the data again when it times out.

For example:
```
container_cpu_usage_seconds_total{namespace=default, container=my-nginx, cpu=total, pod=my-nginx-5dc4865748-mbczh} 2
```
Expression:
```
container_cpu_usage_seconds_total.retagByK8sMeta('service' , K8sRetagType.Pod2Service , 'pod' , 'namespace')
```
Output:
```
container_cpu_usage_seconds_total{namespace=default, container=my-nginx, cpu=total, pod=my-nginx-5dc4865748-mbczh, service='nginx-service.default'} 2
```

### Binary operators

The following binary arithmetic operators are available in MAL:

 - \+ (addition)
 - \- (subtraction)
 - \* (multiplication)
 - / (division)

Binary operators are defined between scalar/scalar, sampleFamily/scalar and sampleFamily/sampleFamily value pairs.

Between two scalars: they evaluate to another scalar that is the result of the operator being applied to both scalar operands:

```
1 + 2
```

Between a sample family and a scalar, the operator is applied to the value of every sample in the sample family. For example:

```
instance_trace_count + 2
```

or

```
2 + instance_trace_count
```

results in

```
instance_trace_count{region="us-west",az="az-1"} 102 // 100 + 2
instance_trace_count{region="us-east",az="az-3"} 22 // 20 + 2
instance_trace_count{region="asia-north",az="az-1"} 35 // 33 + 2
```

Between two sample families, a binary operator is applied to each sample in the sample family on the left and
its matching sample in the sample family on the right. A new sample family with empty name will be generated.
Only the matched tags will be reserved. Samples with no matching samples in the sample family on the right will not be found in the result.

Another sample family `instance_trace_analysis_error_count` is

```
instance_trace_analysis_error_count{region="us-west",az="az-1"} 20
instance_trace_analysis_error_count{region="asia-north",az="az-1"} 11
```

Example expression:

```
instance_trace_analysis_error_count / instance_trace_count
```

This returns a resulting sample family containing the error rate of trace analysis. Samples with region us-east and az az-3
have no match and will not show up in the result:

```
{region="us-west",az="az-1"} 0.2  // 20 / 100
{region="asia-north",az="az-1"} 0.3333  // 11 / 33
```

#### Safe division

The binary `/` operator produces `Infinity` when the right-hand value is `0`, and `NaN` when both
sides are `0` (NaN samples are silently dropped during evaluation). Either result is rarely useful
for downstream metrics. The `safeDiv` method on a sample family substitutes `0` for the result whenever
the divisor is `0`. In other cases it follows normal division semantics, except that dividing by an
empty sample family yields an empty result instead of `Infinity`/`NaN`-style output:

```
gen_ai_server_request_duration_sum.sum(['service_name', 'service_instance_id']).increase('PT1M')
    .safeDiv(gen_ai_server_request_duration_count.sum(['service_name', 'service_instance_id']).increase('PT1M')) * 1000
```

`safeDiv` accepts either a sample family or a scalar number argument. Use it when the denominator
is a counter that may legitimately be zero in a given window (e.g. request count, error count).

### Aggregation Operation

Sample family supports the following aggregation operations that can be used to aggregate the samples of a single sample family,
resulting in a new sample family having fewer samples (sometimes having just a single sample) with aggregated values:

 - sum (calculate sum over dimensions)
 - min (select minimum over dimensions)
 - max (select maximum over dimensions)
 - avg (calculate the average over dimensions)
 - count (calculate the count over dimensions, the last tag will be counted)

These operations can be used to aggregate overall label dimensions or preserve distinct dimensions by inputting `by` parameter( the keyword `by` could be omitted)

```
<aggr-op>(by=[<tag1>, <tag2>, ...])
```

Example expression:

```
instance_trace_count.sum(by=['az'])
```

will output the following result:

```
instance_trace_count{az="az-1"} 133 // 100 + 33
instance_trace_count{az="az-3"} 20
```

___
**Note, aggregation operations affect the samples from one bulk only. If the metrics are reported parallel from multiple instances/nodes
through different SampleFamily, this aggregation would NOT work.**

In the best practice for this scenario, build the metric with labels that represent each instance/node. Then use the 
[AggregateLabels Operation in MQE](../api/metrics-query-expression.md#aggregatelabels-operation) to aggregate the metrics.

This matters most for `increase`, `rate` and `irate`. They compare a counter with its own earlier value, and find that value
by the labels left after the aggregation. If the aggregation drops the label of the instance/node, all of them share one
history, and the counter of one is compared with the earlier value of another.
___

### Function

`Duration` is a textual representation of a time range. The formats accepted are based on the ISO-8601 duration format {@code PnDTnHnMn.nS}
 where a day is regarded as exactly 24 hours.

Examples:
 - "PT20.345S" -- parses as "20.345 seconds"
 - "PT15M"     -- parses as "15 minutes" (where a minute is 60 seconds)
 - "PT10H"     -- parses as "10 hours" (where an hour is 3600 seconds)
 - "P2D"       -- parses as "2 days" (where a day is 24 hours or 86400 seconds)
 - "P2DT3H4M"  -- parses as "2 days, 3 hours and 4 minutes"
 - "P-6H3M"    -- parses as "-6 hours and +3 minutes"
 - "-P6H3M"    -- parses as "-6 hours and -3 minutes"
 - "-P-6H+3M"  -- parses as "+6 hours and -3 minutes"

#### increase
`increase(Duration)`: Calculates the increase in the time range.

#### rate
`rate(Duration)`: Calculates the per-second average rate of increase in the time range.

#### irate
`irate()`: Calculates the per-second instant rate of increase in the time range.

#### tag
`tag({allTags -> })`: Updates tags of samples. User can add, drop, rename and update tags.

#### histogram
`histogram(le: '<the tag name of le>')`: Transforms less-based histogram buckets to meter system histogram buckets.
`le` parameter represents the tag name of the bucket.

**Note** In SkyWalking, the histogram buckets are based on time and will be transformed to the `milliseconds-based`
histogram buckets in the meter system. (If the metrics from the Prometheus are based on the `seconds-based` histogram
buckets, will multiply the bucket value by 1000.)

`le` accepts Prometheus/OpenMetrics (`+Inf` / `-Inf` / `Inf`) and Java (`Infinity` / `-Infinity`) spellings for the
overflow and underflow bounds, mapped to `Long.MAX_VALUE` and `Long.MIN_VALUE`. `NaN` is rejected.

#### histogram_percentile
`histogram_percentile([<p scalar>])`: Represents the meter-system to calculate the p-percentile (0 ≤ p ≤ 100) from the buckets.

A rank reads as the bound of the bucket it falls in. A rank that falls in the overflow bucket (`le` is `+Inf`, which
`histogram()` turns into `Long.MAX_VALUE`) reads the highest finite bound instead, as Prometheus `histogram_quantile`
does. So a percentile that reads the highest finite bound may be above it, and no percentile reads above it: an alarm
condition that needs a value above it, such as `p99 > 10000` on buckets that end at 10000, never fires. A histogram
whose only bucket is the overflow bucket reads `Long.MAX_VALUE`.

#### time
`time()`: Returns the number of seconds since January 1, 1970 UTC.

#### foreach
`forEach([string_array], Closure<Void> each)`: Iterates all samples according to the first array argument, and provide two parameters in the second closure argument:
1. `element`: element in the array.
2. `tags`: tags in each sample.

## Extension Functions

MAL supports extension functions via the `namespace::method()` syntax. Extensions are pluggable modules
that add custom capabilities to MAL without modifying the core language. They are discovered at startup
via Java `ServiceLoader`.

### Syntax

Extension functions are called with a `::` separator between the namespace and method name:

```
metric.sum(['svc']).myext::transform(2.0)
```

The `::` separator distinguishes extension calls from built-in `SampleFamily` methods (like `.sum()`,
`.tag()`, `.filter()`). Method names only need to be unique within their namespace.

Available extension namespaces depend on which extension modules are deployed with the OAP server.

### Supported Parameter Types

Extension methods accept the following argument types from MAL expressions:

| Java Type | MAL Argument Example |
|-----------|---------------------|
| `String` | `"value"` |
| `double` | `2.0` |
| `int` | `100` |
| `List<String>` | `["tag1", "tag2"]` |

The first parameter is always `SampleFamily`, which is automatically bound to the current value in the
method chain. Only the additional parameters need to be specified in the MAL expression.

### Error Handling

The MAL compiler validates extension calls at compile time:
- Unknown namespace or method name results in a compilation error.
- Mismatched argument count results in a compilation error.
- Type mismatches between MAL arguments and Java parameter types result in a compilation error.

### Building Extensions

For developers who want to create custom MAL extension functions, see the
[MAL Extension Developer Guide](../guides/mal-extension.md).

## Down Sampling Operation
MAL should instruct meter-system on how to downsample for metrics. It doesn't only refer to aggregate raw samples to
`minute` level, but also expresses data from `minute` in higher levels, such as `hour` and `day`.

Down sampling function is called `downsampling` in MAL, and it accepts the following types:

- `AVG`: Calculates the average value of the samples.
- `SUM`: Calculates the total sum of the samples.
- `LATEST`: Selects the most recent sample value.
- `SUM_PER_MIN`: Calculates the sum of the samples specifically per minute.
- `MIN`: Selects the minimum sample value.
- `MAX`: Selects the maximum sample value.
- `MEAN`: Calculates the mathematical mean of all sample values.
- `COUNT`: Computes the total number of metric data points or events recorded.

The default type is `AVG`.

If users want to get the latest time from `last_server_state_sync_time_in_seconds`:

```
last_server_state_sync_time_in_seconds.tagEqual('production', 'catalog').downsampling(LATEST)
```

## Metric level function

They extract level relevant labels from metric labels, then informs the meter-system the level and [layer](../../../oap-server/server-core/src/main/java/org/apache/skywalking/oap/server/core/analysis/Layer.java) to which this metric belongs.

 - `service([svc_label1, svc_label2...], Layer)` extracts service level labels from the array argument, extracts layer from `Layer` argument.
 - `instance([svc_label1, svc_label2...], [ins_label1, ins_label2...], Layer)`, or with a properties extractor `instance([svc_label1...], '.', [ins_label1...], '.', Layer, Closure<Map<String, String>> propertiesExtractor)` (the two delimiters join the label values), extracts service level labels from the first array argument,
                                                                        extracts instance level labels from the second array argument, extracts layer from `Layer` argument, `propertiesExtractor` is an optional closure that extracts instance properties from `tags`, e.g. `{ tags -> ['pod': tags.pod, 'namespace': tags.namespace] }`.
 - `endpoint([svc_label1, svc_label2...], [ep_label1, ep_label2...], Layer)` extracts service level labels from the first array argument,
                                                                      extracts endpoint level labels from the second array argument, extracts layer from `Layer` argument.
 - `process([svc_label1, svc_label2...], [ins_label1, ins_label2...], [ps_label1, ps_label2...], layer_lable)` extracts service level labels from the first array argument,
                                                                      extracts instance level labels from the second array argument, extracts process level labels from the third array argument, extracts layer label from fourse argument.
 - `serviceRelation(DetectPoint, [source_svc_label1...], [dest_svc_label1...], Layer)` DetectPoint including `DetectPoint.CLIENT` and `DetectPoint.SERVER`,
   extracts `sourceService` labels from the first array argument, extracts `destService` labels from the second array argument, extracts layer from `Layer` argument.
 - `processRelation(detect_point_label, [service_label1...], [instance_label1...], source_process_id_label, dest_process_id_label, component_label)` extracts `DetectPoint` labels from first argument, the label value should be `client` or `server`.
   extracts `Service` labels from the first array argument, extracts `Instance` labels from the second array argument, extracts `ProcessID` labels from the fourth and fifth arguments of the source and destination.

## Decorate function
`decorate({ me -> me.attr0 = ...})`: Decorate the [MeterEntity](../../../oap-server/server-core/src/main/java/org/apache/skywalking/oap/server/core/analysis/meter/MeterEntity.java) with additional attributes. 
The closure takes the MeterEntity as an argument. This function is used to add additional attributes to the metrics. More details, see [Metrics Additional Attributes](metrics-additional-attributes.md).

## Closures
A closure (`tag`, `filter`, `forEach`, `instance`, `decorate` and a file's `filter`) is a small Groovy-like language:
`if` / `else if` / `else`, `return`, `def x = ...` and typed locals (`String`, `String[]`, `int`, `long`, `double`,
`boolean`, `Map`, `List`), assignment, and labels read and written as `tags.x`, `tags['x']`, `tags.x = v`,
`tags.put(k, v)` and `tags.remove(k)`. A number, boolean or character written to a label is written as its string. A
filter (a rule file's `filter`, or `filter(...)` on an expression) only reads labels; labels are written in `tag`.

| Operators | Semantics |
|---|---|
| `==` `!=` | by value across number types; a string or character against a number compares as the number it reads as (`"3" == 3`); lists and arrays element by element in order (a list against an array too), sets by their elements in any order, and maps by their keys and each key's value, as every DSL compares them |
| `<` `<=` `>` `>=` | numbers by value; a string or character against a number reads as a number (one that is none fails the sample); two strings that both read as numbers compare as numbers (`"10" > "2"`), otherwise as text; null lowest |
| `&&` `\|\|` `!`, `c ? a : b`, `a ?: b`, `?.`, `x in [...]` | Groovy truth: null, false, an empty string, collection or map, and zero are false |
| `+` `-` `*` `/`, unary `-` | whole numbers stay whole (an `Integer` sum wraps, as in Groovy); `/` of two whole numbers is the exact decimal Groovy computes (`7 / 2` is 3.5; into an `int` or `long` it truncates); a decimal literal computes in double; whole numbers divided by zero fail the sample; `+` with a string concatenates onto a string, a number, a character or null on its left, and any value but an array, a collection or a map on its right (`"x" + true`); any other left value (`true + "x"`, an enum such as `me.scopeType + "-x"`), and an array, a collection or a map on either side, is refused; a string times a number is refused |
| `label =~ /re/`, `m[i][j]` | see Regex match in closures |
| `a[i]` | an array, list or string, negative from the end; the index is an `int`; a string's element is the one-character string |

### What a closure can call

A closure calls only:
- the `String` methods `length`, `isEmpty`, `trim`, `toLowerCase`, `toUpperCase`, `startsWith`, `endsWith`, `contains`,
  `indexOf`, `lastIndexOf`, `substring`, `replace`, `replaceAll`, `replaceFirst`, `split`, `charAt`, `equals`,
  `equalsIgnoreCase`, `matches`, `concat`, `toString`;
- `Integer.parseInt` / `valueOf`, `Long.parseLong` / `valueOf`, `Double.parseDouble` / `valueOf`, `String.valueOf`;
- an array's `length` and `size()` (`t.path.split('/').size()`);
- `Arrays.asList`, a list's `get`, `size`, `isEmpty`, `contains`, `indexOf`, and a map's `get`, `getOrDefault`,
  `containsKey`, `size`, `isEmpty`, `keySet`, `values`, with `put` and `remove` on the labels or a map the closure
  built;
- `ProcessRegistry.generateVirtualLocalProcess`, `generateVirtualRemoteProcess`, `generateVirtualProcess`, and the
  constants `ProcessRegistry.LOCAL_VIRTUAL_PROCESS` and `REMOTE_VIRTUAL_PROCESS` (no other static field);
- in `decorate`, the `MeterEntity` getters and setters (`me.serviceName`, `me.attr0 = ...`) and a layer's `name()`;
- `toString()` and `equals()` on any value.

Any other call (`Math`, other classes, other methods) fails the rule's compilation with a message listing these. Where
an argument's type is known only at run time (a ternary of different types, a `def` that holds different types), the
call compiles when every type it can take picks the same method, as Groovy would pick it. This is the set this release
supports; it grows as rules need more (propose an addition in an issue or a pull request).

## Regex match in closures
In a closure, `label =~ /pattern/` matches a label against a regular expression. `m[i][j]` is match `i`, group `j`,
with group 0 the whole match (for a pattern without groups too). A match that is not there fails the sample, so check
the match first: the match is true when the label matched. (A sample a rule file's `filter` fails on is dropped.)
```
{ tags -> def m = (tags.service =~ /^(.+)-v[0-9]+$/); if (m) { tags.service = m[0][1] } }
{ tags -> def m = (tags.service =~ /^(.+)-v[0-9]+$/); tags.base = m ? m[0][1] : tags.service }
```
A group that takes no part in the match is `null` (`m[0][1] ?: 'none'`). To test a label without capturing, use the
match itself in a filter (`{ tags -> tags.job =~ /^prod-/ }`), or `startsWith(...)` / `matches(...)` on the label.

## Configuration file

The OAP can load the configuration at bootstrap. If the new configuration is not well-formed, the OAP fails to start up. The files
are located at `$CLASSPATH/otel-rules`, `$CLASSPATH/meter-analyzer-config`, `$CLASSPATH/envoy-metrics-rules` and `$CLASSPATH/zabbix-rules`.

The file is written in YAML format, defined by the scheme described below. Brackets indicate that a parameter is optional.

A full example can be found [here](../../../oap-server/server-starter/src/main/resources/otel-rules/oap.yaml)

Generic placeholders are defined as follows:

* `<string>`: A regular string.
* `<closure>`: A closure with custom logic.

```yaml
# filter the metrics, only those metrics that satisfy this condition will be passed into the `metricsRules` below.
filter: <closure> # example: '{ tags -> tags.job_name == "vm-monitoring" }'
# expPrefix is executed before the metrics executes other functions.
expPrefix: <string>
# expSuffix is appended to all expression in this file.
expSuffix: <string>
# insert metricPrefix into metric name:  <metricPrefix>_<raw_metric_name>
metricPrefix: <string>
# Metrics rule allow you to recompute queries.
metricsRules:
   [ - <metric_rules> ]
```

### <metric_rules>

```yaml
# The name of rule, which combines with a prefix 'meter_' as the index/table name in storage.
name: <string>
# MAL expression.
exp: <string>
```

### <layer_definitions>

Optional top-level block for declaring custom layers inline alongside the rules that produce
their telemetry. Each entry is funneled through `Layer.register(name, ordinal, normal)`
**before** the rules in the same file compile, so a MAL file is fully self-describing — a new
monitoring target can land as a single MAL file without an enum edit elsewhere in the OAP source.

```yaml
layerDefinitions:
  - name: IOT_FLEET    # upper-snake-case, must match [A-Z][A-Z0-9_]*
    ordinal: 1000      # unique across all layers; >= 1000 recommended
    normal: true       # true = agent-installed (default), false = conjectured/virtual

metricsRules:
  - name: device_battery_percentage
    exp: iot_device_battery_level.tagAverage(['service'], ['host'])
expSuffix: instance(['host'], ['service'], Layer.IOT_FLEET)
```

Notes:
- **Reference a custom layer like a built-in one.** Write `Layer.IOT_FLEET` exactly as you would a
  built-in such as `Layer.GENERAL` — the compiler lowers every `Layer.<NAME>` reference to a runtime
  registry lookup, so a custom layer needs no generated static field. (Because the lookup is by name,
  a misspelled name resolves to `Layer.UNDEFINED` at runtime rather than failing to compile, so keep
  the name in `layerDefinitions:` and the expression in sync.)
- **Storage encoding is the ordinal int**, persisted in BanyanDB / Elasticsearch / JDBC. Every
  OAP node that reads or writes a given layer must agree on its `(name, ordinal)` mapping —
  deploy a MAL file with `layerDefinitions:` identically across all nodes.
- **Identical re-registration is a no-op**, so the same `IOT_FLEET` entry can appear in multiple
  MAL files (and additionally in a LAL file, in `layer-extensions.yml`, or via the
  `LayerExtension` SPI). Conflicting registrations (same name with different ordinal, or same
  ordinal with different name) cause OAP boot to fail loudly with the offending file in the
  stack trace.
- **Ordinals 0–50** are in active use by the OAP distribution's built-in layers; **51–999** are
  reserved by convention for future built-ins. External layers should start at `>= 1000` —
  enforcement is not strict, but staying above the reserved band avoids upgrade-time collisions.

Three other registration paths exist for layers that are **not** specific to a MAL file: an
operator-managed `layer-extensions.yml`, a `LayerExtension` Java SPI for plugin jars, and the
built-in static fields in `Layer.java` for distribution layers. See
[`Layer.java`](../../../oap-server/server-core/src/main/java/org/apache/skywalking/oap/server/core/analysis/Layer.java)
javadoc for the full picture.

## More Examples

Please refer to [OAP Self-Observability](../../../oap-server/server-starter/src/main/resources/otel-rules/oap.yaml).
