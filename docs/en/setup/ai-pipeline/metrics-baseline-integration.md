# Metrics Baseline Calculation and Alerting

Metrics baseline calculation and alerting is a feature that calculates the baseline of metrics data and feed for the
alarm engine as additional metrics to setup rules for alerting.
[Alarm docs](../backend/backend-alarm.md#use-the-baseline-predicted-value-to-trigger-the-alarm) has more details about
how to use the baseline, and further about MQE usages of the baseline values.

SkyAPM community provides a default implementation [SkyAPM/SkyPredictor](https://github.com/SkyAPM/SkyPredictor).
It has complete support for the baseline calculation by following SkyWalking's metrics data model through GraphQL, and
feed baseline data back to the OAP server through the following gRPC service per SkyWalking requirement..

```protobuf
service AlarmBaselineService {
  // Query the supported metrics names.
  rpc querySupportedMetricsNames(google.protobuf.Empty) returns (AlarmBaselineMetricsNames);
  // Query the predicted metrics of the given service.
  rpc queryPredictedMetrics(AlarmBaselineRequest) returns (AlarmBaselineResponse);
}
```

You could find the protocol definition
in [AlarmBaseline.proto](../../../../oap-server/ai-pipeline/src/main/proto/baseline.proto).

OAP asks the baseline server for the predictions of a service once an hour, and loads them up to 24 hours ahead. When the
server fails, or does not answer within 30 seconds, OAP continues with the loaded predictions, so the alarm rules with
`baseline()` keep working for about a day. The predictions are only in memory, so they are lost when OAP restarts. After a
failure, OAP does not ask the server for 60 seconds.

When no prediction is left, `baseline()` returns no values, as if there was no baseline server. The alarm rules without it
still work, and an alarm that is firing because of the baseline is reported as recovered. Some expressions send a false
alarm in this case, see the [Alarm docs](../backend/backend-alarm.md#use-the-baseline-predicted-value-to-trigger-the-alarm).
