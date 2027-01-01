# Alerting
Alerting mechanism measures system performance according to the metrics of services/instances/endpoints from different layers.
Alerting kernel is an in-memory, time-window based queue.

The alerting core is driven by a collection of rules defined in `config/alarm-settings.yml.`
There are three parts to alerting rule definitions.
1. [alerting rules](#rules). They define how metrics alerting should be triggered and what conditions should be considered.
1. [hooks](#hooks). The list of hooks, which should be called after an alerting is triggered.

## Entity name
Defines the relation between scope and entity name.
- **Service**: Service name
- **Instance**: {Instance name} of {Service name}
- **Endpoint**: {Endpoint name} in {Service name}
- **Service Relation**: {Source service name} to {Dest service name}
- **Instance Relation**: {Source instance name} of {Source service name} to {Dest instance name} of {Dest service name}
- **Endpoint Relation**: {Source endpoint name} in {Source Service name} to {Dest endpoint name} in {Dest service name}

## Rules
An alerting rule is made up of the following elements:
- **Rule id**. A unique name shown in the alarm message. It must end with `_rule`.
- **Expression**. A [MQE](../../api/metrics-query-expression.md) expression that defines the conditions of the rule.
The result type must be `SINGLE_VALUE` and the root operation of the expression must be a 
[Compare Operation](../../api/metrics-query-expression.md#compare-operation) or [Bool Operation](../../api/metrics-query-expression.md#bool-operation) which provides `1`(true) or `0`(false) result.
When the result is `1`(true), the alarm will be triggered.
For example, `avg(service_resp_time / 1000) > 1` is a valid expression to indicate the request latency is slower than 1s. The typical illegal expressions are
    - `avg(service_resp_time > 1000) + 1` expression root doesn't use `Compare Operation`
    - `service_resp_time > 1000` expression return a `TIME_SERIES_VALUES` type of values rather than a `SINGLE_VALUE` value.
    - `avg(top_n(service_resp_time, 10, des)) > 1000` the [TopN Operation](../../api/metrics-query-expression.md#topn-operation) is not supported in alarm rules.

The metrics names in the expression could be found in the [list of all potential metrics name](#list-of-all-potential-metrics-name) doc.
- **Include names**. Entity names that are included in this rule. Please follow the [entity name definitions](#entity-name).
- **Exclude names**. Entity names that are excluded from this rule. Please follow the [entity name definitions](#entity-name).
- **Include names regex**. A regex that includes entity names. If both include-name list and include-name regex are set, both rules will take effect.
- **Exclude names regex**. A regex that excludes entity names. Both rules will take effect if both include-label list and include-label regex are set.
- **Tags**. Tags are key/value pairs that are attached to alarms. Tags are used to specify distinguishing attributes of alarms that are meaningful and relevant to users. If you want to make these tags searchable on the SkyWalking UI, you may set the tag keys in `core/default/searchableAlarmTags` or through the system environment variable `SW_SEARCHABLE_ALARM_TAG_KEYS`. The key `level` is supported by default.
- **Period**. The size of metrics cache in minutes for checking the alarm conditions. This is a time window that corresponds to the backend deployment env time.
- **Hooks**. Binding the specific ids of the hooks when the alarm is triggered.
  The id format is `{hookType}.{hookName}` (slack.custom1 e.g.) and must be defined in the `hooks` section of the `alarm-settings.yml` file.
  If the hook id is not specified, the global hook will be used.
- **Silence period**. After the alarm is triggered at Time-N (TN), there will be silence during the **TN -> TN + period**.
By default, it works in the same manner as **period**. The same Alarm (having the same ID in the same metrics name) may only be triggered once within a period. 
- **Recovery observation period**. Defines the number of consecutive periods that the alarm condition must remain false before the alarm is considered recovered. When the alarm condition becomes false, the system enters an observation period. If the condition remains false for the specified number of periods, a recovery notification is sent. If the condition becomes true again during the observation period, the alarm returns to the FIRING state. 
The default value is 0, which means immediate recovery notification when the condition becomes false. 
**Notice:** because the alarm will not be triggered again during the silence period, recovery won't be triggered during the silence period after an alarm is fired. It will be in the OBSERVING_RECOVERY state, the recovery will be triggered only after the silence period is over and the condition remains false for the specified observation periods.

The recovery of an alarm starts only when the condition is false and the period has a value of a newer minute than when the condition was true the last time. When a service, an instance or an endpoint stops reporting before that, its alarm stays open and no recovery is sent, because missing data doesn't show that the problem is gone.
This also applies when the condition becomes false only because old values have left the window. An update of a minute that was already there doesn't count as new data.
A recovery that has started is completed after the observation period, also without new data, as long as the window still has values.
When the window has no values left, OAP removes it. If the entity reports again after that, the earlier alarm doesn't recover, and a new alarm is triggered when the condition is true.


Such as for a metric, there is a shifting window as following at T7.

| T1     | T2     | T3     | T4     | T5     | T6     | T7     |
|--------|--------|--------|--------|--------|--------|--------|
| Value1 | Value2 | Value3 | Value4 | Value5 | Value6 | Value7 |

* `Period`(Time point T1 ~ T7) are continuous data points for minutes. Notice, alerts are not supported above minute-by-minute periods as they would not be efficient.
* Values(Value1 ~ Value7) are the values or labeled values for every time point.
* `Expression` is calculated based on the metric values(Value1 ~ Value7). 
For example, expression `avg(service_resp_time) > 1000`, if the value are `1001, 1001, 1001, 1001, 1001, 1001, 1001`, 
the calculation is `((1001 + 10001 + ... + 1001) / 7) > 1000` and the result would be `1`(true). Then the alarm would be triggered.
* In every minute, the window would shift automatically. At T8, Value8 would be cached, and T1/Value1 would be removed from the window.
* If Value8 is 890, the expression will be calculated based on the metric values from T2 to T8, which are `1001, 1001, 1001, 1001, 1001, 1001, 990`. The calculation becomes `((1001 + 1001 + ... + 890) / 7) < 1000`, and the result would be `0`(false). Consequently, the alarm enters an observation period for recovery. If the `Recovery observation period`is not set or is set to `0`, the alarm is considered recovered immediately, and a recovery notification is sent. Otherwise, the system will wait and observe the condition over the specified number of subsequent periods before declaring recovery.

**NOTE**: 
* If the expression include labeled metrics and result has multiple labeled value(e.g. `sum(service_percentile{p='50,75'} > 1000) >= 3`), the alarm will be triggered if any of the labeled value result matches 3 times of the condition(P50 > 1000 or P75 > 1000).
* One alarm rule is targeting the same entity level, such as service-level expression (`avg(service_resp_time) > 1000`).
  Set entity names(Include/Exclude names...) according to metrics entity levels,
  do not include different entity levels metrics in the same expression, such as service metrics and endpoint metrics.

```yaml
rules:
  # Rule unique id, must be ended with `_rule`.
  endpoint_percent_rule:
    # A MQE expression and the root operation of the expression must be a Compare Operation.
    expression: sum((endpoint_sla / 100) < 75) >= 3
    # The length of time to evaluate the metrics
    period: 10
    # How many times of checks, the alarm keeps silence after alarm triggered, default as same as period.
    silence-period: 10
    # Number of periods to wait before considering the alarm recovered,default as 0.
    recovery-observation-period: 2
    message: Successful rate of endpoint {name} is lower than 75%
    tags:
      level: WARNING
  service_percent_rule:
    expression: sum((service_sla / 100) < 85) >= 4
    # [Optional] Default, match all services in this metrics
    include-names:
      - service_a
      - service_b
    exclude-names:
      - service_c
    period: 10
    message: Service {name} successful rate is less than 85%
  service_resp_time_percentile_rule:
    expression: sum(service_percentile{p='50,75,90,95,99'} > 1000) >= 3
    period: 10
    silence-period: 5
    message: Percentile response time of service {name} alarm in 3 minutes of last 10 minutes, due to more than one condition of p50 > 1000, p75 > 1000, p90 > 1000, p95 > 1000, p99 > 1000
  meter_service_status_code_rule:
    expression: sum(aggregate_labels(meter_status_code{status='4xx,5xx'},sum) > 10) > 3
    period: 10
    silence-period: 5
    message: The request number of entity {name} 4xx and 5xx status is more than expected.
    hooks:
      - "slack.custom1"
      - "pagerduty.custom1"
  comp_rule:
    expression: (avg(service_sla / 100) > 80) && (avg(service_percentile{p='0'}) > 1000)
    period: 10
    message: Service {name} avg successful rate is less than 80% and P50 of avg response time is over 1000ms in last 10 minutes.
    tags:
      level: CRITICAL
    hooks:
      - "slack.default"
      - "slack.custom1"
      - "pagerduty.custom1"
```


### Default alarm rules
For convenience's sake, we have provided a default `alarm-setting.yml` in our release. It includes the following rules:
1. Service average response time over 1s in the last 3 minutes.
1. Service success rate lower than 80% in the last 2 minutes.
1. Percentile of service response time over 1s in the last 3 minutes
1. Service Instance average response time over 1s in the last 2 minutes, and the instance name matches the regex.
1. Endpoint average response time over 1s in the last 2 minutes.
1. Database access average response time over 1s in the last 2 minutes.
1. Endpoint relation average response time over 1s in the last 2 minutes.

### List of all potential metrics name
The metrics names are defined in the official [OAL scripts](../../guides/backend-oal-scripts.md) and [MAL scripts](../../concepts-and-designs/mal.md).

Currently, metrics from the **Service**, **Service Instance**, **Endpoint**, **Service Relation**, **Service Instance Relation**, **Endpoint Relation** scopes could be used in Alarm, and the **Database access** scope is the same as **Service**.

Submit an issue or a pull request if you want to support any other scopes in Alarm.

### Use the Baseline Predicted Value to trigger the Alarm
Since 10.2.0, SkyWalking supports using the baseline predicted value in the alarm rule expression. 
The MQE expression can refer to [Baseline Operation](../../api/metrics-query-expression.md#baseline-operation).

For example, the following rule will compare the service response time with the baseline predicted value in each time bucket, and
when the service response time is higher than the baseline predicted value in 3 minutes of the last 10 minutes, the alarm will be triggered.

```yaml
rules:
  service_resp_time_rule:
    expression: sum(service_resp_time > baseline(service_resp_time, upper)) > 3
    period: 10
    message: Service {name} response time is higher than the baseline predicted value in 3 minutes of last 10 minutes.
```

Note, the baseline predicted value is calculated based on the historical data of the same time window in the past, which
is through [AI powered baseline calculation](../ai-pipeline/metrics-baseline-integration.md).

`baseline()` returns no values when there is no prediction, for example when the baseline server has been down for more than
a day, or has no prediction for the service yet. What the rule does then depends on its expression:

- `sum(service_resp_time > baseline(service_resp_time, upper)) > 3` sends no alarm, because a minute without a predicted
  value is not counted.
- `sum(service_cpm) > sum(baseline(service_cpm, upper))` sends a false alarm, because the `sum` of no values is `0`. Use
  `avg(service_cpm) > avg(baseline(service_cpm, upper))` instead, which sends no alarm, because the `avg` of no values has no
  value to compare with.

## Hooks
Hooks are a way to send alarm messages to the outside world. SkyWalking supports multiple hooks of the same type, each hook can support different configurations. 
For example, you can configure two Slack hooks, one id is `default` and set `is-default: true` means this hook will apply on all `Alarm Rules` **without config** `hooks`.
Another id is `custom1` will only apply on the `Alarm Rules` which **with config** `hooks` and include the id `slack.custom1`.

```yaml
hooks:
  slack:
    # default here is just a name, set the field 'is-default: true' if this notification hook is expected to be default globally.
    default:
      # If true, this hook will apply on all rules, unless a rule has its own specific hook. Could have more than one default hooks in the same hook type.
      is-default: true 
      text-template: |-
        {
          "type": "section",
          "text": {
            "type": "mrkdwn",
            "text": ":alarm_clock: *Apache Skywalking Alarm* \n **%s**."
          }
        }
      recovery-text-template: |-
        {
          "type": "section",
          "text": {
            "type": "mrkdwn",
            "text": ":green_heart: *Apache SkyWalking Alarm Recovered*  \n **%s**."
          }
        }  
      webhooks:
        - https://hooks.slack.com/services/x/y/zssss
    custom1:
      text-template: |-
        {
          "type": "section",
          "text": {
            "type": "mrkdwn",
            "text": ":alarm_clock: *Apache Skywalking Alarm* \n **%s**."
          }
        }
      webhooks:
        - https://hooks.slack.com/services/x/y/custom1
```

The text templates of the Slack, WeChat, DingTalk and Feishu hooks are JSON documents. OAP puts the alarm message into their `%s` as the text of a JSON string, so a quote, a backslash or a line break in the `message` of a rule or in an entity name is sent as it is. Write the `message` as plain text, without JSON escapes: a `\n` typed in it is sent as these two characters, as the other hooks do. For a line break, put `\n` in the template, or a real line break in the `message`.

Currently, SkyWalking supports the following hook types:

### Webhook
The Webhook requires the peer to be a web container. The alarm message will be sent through HTTP post by `application/json` content type after you have set up Webhook hooks as follows: 
```yml
webhook:
  default:
    is-default: true
    urls:
      - http://ip:port/xxx
      - http://ip:port/yyy
    custom1:
      urls:
        - http://127.0.0.1/custom1
      recovery-urls:
        - http://127.0.0.1/custom1
      # headers config is provided to add custom configurations or authentications that are required from the server side.
      headers:
        Authorization: Bearer bearer_token
    custom2:
      urls:
        - http://127.0.0.1/custom2
      recovery-urls:
        - http://127.0.0.1/custom2
      # headers config is provided to add custom configurations or authentications that are required from the server 
      headers:
        Authorization: Basic basic_token
    custom3:
      urls:
        - http://127.0.0.1/internal-hook
      # headers config is provided to add custom configurations or authentications that are required from the server 
      headers:
        x-company-token: whatever-token-defined-internally-within-the-company
        x-company-header: arbitrary-additional-http-headers
```

The JSON format is based on `List<org.apache.skywalking.oap.server.core.alarm.AlarmMessage>` with the following key information:
- **scopeId**, **scope**. All scopes are defined in `org.apache.skywalking.oap.server.core.source.DefaultScopeDefine`.
- **name**. Target scope entity name. Please follow the [entity name definitions](#entity-name).
- **uuid** : The unique identifier (UUID) of the alarm, which is consistent between the trigger and recovery messages.
- **id0**. The ID of the scope entity that matches with the name. When using the relation scope, it is the source entity ID.
- **id1**. When using the relation scope, it is the destination entity ID. Otherwise, it is empty.
- **ruleName**. The rule name configured in `alarm-settings.yml`.
- **alarmMessage**. The alarm text message.
- **startTime**. The time, in milliseconds since the Unix epoch (January 1, 1970 UTC), when the alarm was triggered.
- **recoveryTime**. The time, in milliseconds since the Unix epoch (January 1, 1970 UTC), when the alarm was recovered. This value is `null` if the alarm has not been recovered.
- **tags**. The tags configured in `alarm-settings.yml`.

See the following example:
```json
[{
  "scopeId": 1, 
  "scope": "SERVICE",
  "name": "serviceA", 
  "uuid": "uuid1",
  "id0": "12",  
  "id1": "",  
  "ruleName": "service_resp_time_rule",
  "alarmMessage": "alarmMessage xxxx",
  "startTime": 1560524171000,
  "recoveryTime": 1560524351000,
  "tags": [{
        "key": "level",
        "value": "WARNING"
     }]
}, {
  "scopeId": 1,
  "scope": "SERVICE",
  "name": "serviceB",
  "uuid": "uuid2", 
  "id0": "23",
  "id1": "",
  "ruleName": "service_resp_time_rule",
  "alarmMessage": "alarmMessage yyy",
  "startTime": 1560524171000,
    "tags": [{
        "key": "level",
        "value": "CRITICAL"
    }]
}]
```

### gRPC
The alarm message will be sent through remote gRPC method by `Protobuf` content type after you have set up gRPC hooks as follows:
```yml
gRPC:
  default:
    is-default: true
    target-host: ip
    target-port: port
```

The message contains key information which are defined in `oap-server/server-alarm-plugin/src/main/proto/alarm-hook.proto`.

Part of the protocol looks like this:
```protobuf
message AlarmMessage {
    int64 scopeId = 1;
    string scope = 2;
    string name = 3;
    string id0 = 4;
    string id1 = 5;
    string ruleName = 6;
    string alarmMessage = 7;
    int64 startTime = 8;
    AlarmTags tags = 9;
    string uuid = 10;
}

message AlarmRecoveryMessage {
    int64 scopeId = 1;
    string scope = 2;
    string name = 3;
    string id0 = 4;
    string id1 = 5;
    string ruleName = 6;
    string alarmMessage = 7;
    int64 startTime = 8;
    AlarmTags tags = 9;
    string uuid = 10;
    int64 recoveryTime = 11;
}

message AlarmTags {
    // String key, String value pair.
    repeated KeyStringValuePair data = 1;
}

message KeyStringValuePair {
    string key = 1;
    string value = 2;
}
```

### Slack Chat
Follow the [Getting Started with Incoming Webhooks guide](https://api.slack.com/messaging/webhooks) and create new Webhooks.

The alarm message will be sent through HTTP post by `application/json` content type if you have configured Slack Incoming Webhooks as follows:
```yml
slack:
  default:
    is-default: true
    text-template: |-
      {
        "type": "section",
        "text": {
          "type": "mrkdwn",
          "text": ":alarm_clock: *Apache Skywalking Alarm* \n **%s**."
        }
      }
    recovery-text-template: |-
      {
        "type": "section",
        "text": {
          "type": "mrkdwn",
          "text": ":green_heart: *Apache SkyWalking Alarm Recovered* \n **%s**."
        }
      } 
    webhooks:
    - https://hooks.slack.com/services/x/y/z
```

### WeChat
Note that only the WeChat Company Edition (WeCom) supports WebHooks. To use the WeChat WebHook, follow the [Wechat Webhooks guide](https://open.work.weixin.qq.com/help2/pc/14931).
The alarm message will be sent through HTTP post by `application/json` content type after you have set up Wechat Webhooks as follows:
```yml
wechat:
  default:
    is-default: true
    text-template: |-
      {
        "msgtype": "text",
        "text": {
          "content": "Apache SkyWalking Alarm: \n %s."
        }
      }
    recovery-text-template: |-
      {
        "msgtype": "text",
        "text": {
          "content": "Apache SkyWalking Alarm Recovered: \n %s."
        }
      }
    webhooks:
    - https://qyapi.weixin.qq.com/cgi-bin/webhook/send?key=dummy_key
```

### DingTalk
Follow the [Dingtalk Webhooks guide](https://open.dingtalk.com/document/dingstart/custom-bot-creation-and-installation) and create new Webhooks.
You can configure an optional secret for an individual webhook URL for security purposes.
The alarm message will be sent through HTTP post by `application/json` content type if you have configured DingTalk Webhooks as follows:
```yml
dingtalk:
  default:
    is-default: true
    text-template: |-
      {
        "msgtype": "text",
        "text": {
          "content": "Apache SkyWalking Alarm: \n %s."
        }
      }
    recovery-text-template: |-
      {
        "msgtype": "text",
        "text": {
          "content": "Apache SkyWalking Alarm Recovered: \n %s."
        }
      }
    webhooks:
    - url: https://oapi.dingtalk.com/robot/send?access_token=dummy_token
      secret: dummysecret
```

### Feishu
Follow the [Feishu Webhooks guide](https://www.feishu.cn/hc/zh-cn/articles/360024984973) and create new Webhooks.
You can configure an optional secret for an individual webhook URL for security purposes.
If you want to direct a text to a user, you can configure `ats`, which is Feishu's user_id and separated by "," .
The alarm message will be sent through HTTP post by `application/json` content type if you have configured Feishu Webhooks as follows:
```yml
feishu:
  default:
    is-default: true
    text-template: |-
      {
        "msg_type": "text",
        "content": {
          "text": "Apache SkyWalking Alarm: \n %s."
        },
        "ats":"feishu_user_id_1,feishu_user_id_2"
      }
    recovery-text-template: |-
      {
        "msg_type": "text",
        "content": {
          "text": "Apache SkyWalking Alarm Recovered: \n %s."
        },
         "ats":"feishu_user_id_1,feishu_user_id_2"
      }
    webhooks:
    - url: https://open.feishu.cn/open-apis/bot/v2/hook/dummy_token
      secret: dummysecret
```

### WeLink
Follow the [WeLink Webhooks guide](https://open.welink.huaweicloud.com/apiexplorer/#/apiexplorer?type=internal&method=POST&path=/welinkim/v1/im-service/chat/group-chat) and create new Webhooks.
The alarm message will be sent through HTTP post by `application/json` content type if you have configured WeLink Webhooks as follows:
```yml
welink:
  default:
    is-default: true
    text-template: "Apache SkyWalking Alarm: \n %s."
    recovery-text-template: "Apache SkyWalking Alarm Recovered: \n %s."
    webhooks:
    # you may find your own client_id and client_secret in your app, below are dummy, need to change.
    - client-id: "dummy_client_id"
      client-secret: dummy_secret_key
      access-token-url: https://open.welink.huaweicloud.com/api/auth/v2/tickets
      message-url: https://open.welink.huaweicloud.com/api/welinkim/v1/im-service/chat/group-chat
      # if you send to multi group at a time, separate group_ids with commas, e.g. "123xx","456xx"
      group-ids: "dummy_group_id"
      # make a name you like for the robot, it will display in group
      robot-name: robot
```


### PagerDuty
The PagerDuty hook is based on [Events API v2](https://developer.pagerduty.com/docs/ZG9jOjExMDI5NTgw-events-api-v2-overview).

Follow the [Getting Started](https://developer.pagerduty.com/docs/ZG9jOjExMDI5NTgw-events-api-v2-overview#getting-started) section to create an **Events API v2** integration on your PagerDuty service and copy the integration key.

Then configure as follows:
```yml
pagerduty:
  default:
    is-default: true
    text-template: "Apache SkyWalking Alarm: \n %s."
    recovery-text-template: "Apache SkyWalking Alarm Recovered: \n %s."
    integration-keys:
    - 5c6d805c9dcf4e03d09dfa81e8789ba1
```

You can also configure multiple integration keys.

With `recovery-text-template`, OAP resolves the PagerDuty incident when the alarm recovers. The alarms of the same rule and
entity then share one open incident: an alarm that still fires after the silence period is added to it and doesn't open
another one. Without `recovery-text-template`, OAP doesn't report recoveries. Every alarm opens its own incident, and you
resolve it in PagerDuty.

If several SkyWalking clusters monitor services with the same names, use a separate integration key for each cluster.
Otherwise, a recovery in one cluster can resolve the incident of another.

`events-api-url` is optional and defaults to the US service region endpoint, `https://events.pagerduty.com/v2/enqueue`.
If your PagerDuty account is in the EU service region, set it to the EU endpoint so that alarms are delivered directly
instead of being forwarded through the US region:

```yml
pagerduty:
  default:
    is-default: true
    text-template: "Apache SkyWalking Alarm: \n %s."
    events-api-url: https://events.eu.pagerduty.com/v2/enqueue
    integration-keys:
    - dummy-integration-key
```

The integration key is sent in the request body, so this endpoint should always use `https`. OAP logs a warning at
startup if a non-`https` URL is configured.

### Discord
Follow the [Discord Webhooks guide](https://support.discord.com/hc/en-us/articles/228383668-Intro-to-Webhooks) and create a new webhook.

Then configure as follows:
```yml
discord:
  default:
    is-default: true
    text-template: "Apache SkyWalking Alarm: \n %s."
    recovery-text-template: "Apache SkyWalking Alarm Recovered: \n %s."
    webhooks:
    - url: https://discordapp.com/api/webhooks/1008166889777414645/8e0Am4Zb-YGbBqqbiiq0jSHPTEEaHa4j1vIC-zSSm231T8ewGxgY0_XUYpY-k1nN4HBl
      username: robot
```

### HTTP delivery timeout
Every HTTP-based hook (Webhook, Slack, WeChat, DingTalk, Feishu, WeLink, PagerDuty and Discord) bounds each HTTP request
it sends by one deadline, covering connecting, waiting for the response and reading the response body. A hook that sends
more than one request for an alarm gets the full deadline for each of them, for example WeLink fetching its access token
before sending the message. The gRPC hook does not use it.

The deadline is set in `config/application.yml`, not in `alarm-settings.yml`, so it does not change dynamically:

```yaml
alarm:
  default:
    httpTimeout: ${SW_ALARM_HTTP_TIMEOUT:12} # seconds
```

The default is `12` seconds. Values `<= 0` fall back to `12`.

### gRPC delivery timeout
Each gRPC alarm/recovery stream uses one deadline (connect + wait for the peer). It does not use `httpTimeout`.

```yaml
alarm:
  default:
    grpcTimeout: ${SW_ALARM_GRPC_TIMEOUT:10} # seconds
```

Default `10` seconds; `<= 0` falls back to `10`. Set in `config/application.yml` (not `alarm-settings.yml`), so it is not dynamic.

### Alarm delivery so11y metrics
When the OAP [telemetry](backend-telemetry.md) selector is `prometheus` (process-local scrape, default port `:1234`),
each finished alarm hook delivery records up to three metric families:

| Metric | Labels | Meaning |
| --- | --- | --- |
| `alarm_http_delivery_total` | `hook_type`, `result` | One increment per finished delivery attempt |
| `alarm_http_delivery_status_total` | `hook_type`, `status_class` | One increment per response, by its HTTP status class |
| `alarm_http_delivery_latency_seconds` | `hook_type` | Histogram of delivery wall time in seconds (`_bucket` / `_count` / `_sum`) |

Every series also carries `sw_backend_instance`.
`hook_type` is one of `webhook` / `slack` / `wechat` / `dingtalk` / `feishu` / `welink` / `pagerduty` / `discord` / `gRPC`.
`status_class` is one of `2xx` / `3xx` / `4xx` / `5xx` / `other`. HTTP hooks record it after the whole response body has
been read; after a redirect it describes the final response. gRPC hooks do not record `alarm_http_delivery_status_total`.
`result` says why a delivery succeeded or failed:

| `result` | Meaning |
| --- | --- |
| `success` | A 2xx response whose body reports no platform error |
| `auth_failed` | HTTP 401 / 403, or a platform error code for a bad token, key, signature or IP whitelist |
| `rate_limited` | HTTP 429, or a platform error code for frequency control |
| `rejected` | Any other response below 500 that is not a success, or any other platform error code, such as a missing keyword |
| `server_error` | HTTP 5xx, or a platform error code for a server-side failure |
| `token_error` | The WeLink access-token request got no response, or a response that could not be read |
| `timeout` | No complete response within `httpTimeout` |
| `io_error` | The request failed without a response, for example a refused or reset connection, or a DNS or TLS failure |
| `interrupted` | The delivery thread was interrupted |

For `hook_type=gRPC`, each finished alarm or recovery stream is one delivery attempt (alarms and recoveries share the
same `hook_type`). A failed stream maps gRPC status codes to the same `result` labels: `DEADLINE_EXCEEDED` → `timeout`;
`UNAVAILABLE` → `io_error`; `UNAUTHENTICATED` / `PERMISSION_DENIED` → `auth_failed`; `RESOURCE_EXHAUSTED` →
`rate_limited`; `UNKNOWN` / `INTERNAL` / `DATA_LOSS` / `UNIMPLEMENTED` → `server_error`; any other code (including peer
`CANCELLED`) → `rejected`. An OAP wait interrupted is `interrupted` and wins over a concurrent stream status such as
`DEADLINE_EXCEEDED`.

DingTalk, WeCom (`wechat`), Feishu and WeLink answer a message they refuse with an error code in the body, often with
HTTP 200. Such a response counts by its error code, with the `status_class` of its HTTP status, and is logged as a
failure like a non-2xx response.

WeLink fetches an access token before it sends the messages of a webhook URL. A successful token request is not a
delivery and is not counted. A failed one is counted once, with the result its response gives, such as `auth_failed`
for rejected credentials, and the messages of that URL are not sent.

The [OAP self observability dashboard](dashboards-so11y.md) charts these metrics as
`meter_oap_instance_alarm_http_delivery_count`, `meter_oap_instance_alarm_http_delivery_status_count` and
`meter_oap_instance_alarm_http_delivery_latency_percentile`, and the OAP
[Grafana dashboards](backend-telemetry.md#grafana-visualization) chart the raw series.

## Metrics with an implausible time
The alarm rules evaluate a metric at the time it carries, which usually comes from the clock of the monitored service.
Metrics whose time doesn't fit are ignored by the rules:

- **Too new**: compared by minute, the metric is two or more minutes ahead of the clock of the OAP server. One minute
  ahead is accepted. So a service whose clock is always two or more minutes ahead gets no alarms.
- **Too old**: the metric is before the time window of the rule.

This only affects alarms. The metrics are still stored and can be queried, unless they are older than the
[TTL](ttl.md).

When the OAP [telemetry](backend-telemetry.md) selector is `prometheus`, these counters show the metrics with such a time:

| Metric | Labels | Meaning |
| --- | --- | --- |
| `alarm_metrics_too_new_total` | | One increment per metric that is too new. All rules ignore it |
| `alarm_metrics_too_old_total` | | One increment per metric and rule that ignores it as too old |
| `metrics_persistent_too_new_total` | | One increment per metric that is too new when it reaches the minute persistence worker, whether an alarm rule matches it or not. It is still stored |
| `metrics_persistent_expired_total` | `dimensionality` | One increment per metric that is not stored, because it is older than the TTL |

These counters count metrics after the initial aggregation of the OAP server, not the telemetry samples it receives. One
metric can stand for many samples of an entity in a minute.

If one of the too new counters increases, synchronize the clocks of the monitored services and the OAP servers, for
example through NTP. The debug log of `NotifyHandler` names the metrics and the entities the alarm rules ignore.

The [OAP self observability dashboard](dashboards-so11y.md) has these metrics as
`meter_oap_instance_alarm_metrics_too_new_count`, `meter_oap_instance_alarm_metrics_too_old_count`,
`meter_oap_instance_metrics_persistent_too_new_count` and `meter_oap_instance_metrics_persistent_expired_count`.

## Update the settings dynamically
Since 6.5.0, the alerting settings can be updated dynamically at runtime by [Dynamic Configuration](dynamic-config.md),
which will override the settings in `alarm-settings.yml`.

In order to determine whether an alerting rule is triggered or not, SkyWalking needs to cache the metrics of a time window for
each alerting rule. If any attribute (`expression`, `period`, etc.) of a rule is changed,
the sliding window will be destroyed and re-created, causing the Alarm of this specific rule to restart again.

### Keys with data types of alerting rule configuration file

| Alerting element            | Configuration property key  | Type           | Description        |
| --------------------------- | --------------------------- | -------------- | ------------------ |
| Expression                  | expression                  | string         | MQE expression     |
| Include names               | include-names               | string array   |                    |
| Exclude names               | exclude-names               | string array   |                    |
| Include names regex         | include-names-regex         | string         | Java regex Pattern |
| Exclude names regex         | exclude-names-regex         | string         | Java regex Pattern |
| Tags                        | tags                        | key-value pair |                    |
| Period                      | period                      | int            |                    |
| Silence period              | silence-period              | int            |                    |
| Recovery observation period | recovery-observation-period | int            |                    |
| Message                     | message                     | string         |                    |
| Hooks                       | hooks                       | string array   |                    |

## Alarm state transition
The overall alarm state transition after the introduction of alarm restoration detection and notification since version 10.4.0 is as follows:

```mermaid
stateDiagram-v2
    [*] --> NORMAL
    NORMAL --> FIRING: Expression true<br/>not in silence period
    
    FIRING --> SILENCED_FIRING: Expression true<br/>in silence period,<br/>or expression false without new data
    FIRING --> OBSERVING_RECOVERY: Expression false<br/>in recovery window or in silence period
    FIRING --> RECOVERED: Expression false<br/>not in recovery window and not in silence period
  
    OBSERVING_RECOVERY --> FIRING: Expression true<br/>not in silence period
    OBSERVING_RECOVERY --> SILENCED_FIRING: Expression true<br/>in silence period or in silence period
    OBSERVING_RECOVERY --> RECOVERED: Expression false<br/>not in recovery window and not in silence period

    SILENCED_FIRING --> RECOVERED: Expression false<br/>not in recovery window and not in silence period
    SILENCED_FIRING --> OBSERVING_RECOVERY: Expression false<br/>in recovery window or in silence period

    RECOVERED --> FIRING: Expression true<br/>not in silence period
    RECOVERED --> NORMAL: Expression false
```

From FIRING and SILENCED_FIRING, the other transitions with `Expression false` need new data: a value of a newer minute than when the expression was true the last time.
Without it, the alarm doesn't recover. It can still fire again when the expression is true, with the values that are left.
