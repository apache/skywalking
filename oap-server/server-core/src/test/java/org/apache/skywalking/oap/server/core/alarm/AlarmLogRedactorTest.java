/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * contributor license agreements.  See the NOTICE file distributed with
 * this work for additional information regarding copyright ownership.
 * The ASF licenses this file to You under the Apache License, Version 2.0
 * (the "License"); you may not use this file except in compliance with
 * the License.  You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 *
 */

package org.apache.skywalking.oap.server.core.alarm;

import java.net.URI;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AlarmLogRedactorTest {

    @Test
    void redactsPathTokensForCommonWebhookUrls() {
        String slack = AlarmLogRedactor.redactUrl(
            "https://hooks.slack.com/services/T000/B000/SECRET-WEBHOOK-TOKEN");
        assertTrue(slack.contains("hooks.slack.com"));
        assertFalse(slack.contains("SECRET-WEBHOOK-TOKEN"));

        String discord = AlarmLogRedactor.redactUrl(
            "https://discord.com/api/webhooks/123456789/DISCORD-SECRET-TOKEN");
        assertFalse(discord.contains("DISCORD-SECRET-TOKEN"));
        assertFalse(discord.contains("123456789"));

        String feishu = AlarmLogRedactor.redactUrl(
            "https://open.feishu.cn/open-apis/bot/v2/hook/FEISHU-SECRET-TOKEN");
        assertFalse(feishu.contains("FEISHU-SECRET-TOKEN"));
        assertTrue(feishu.contains("/open-apis/bot/v2/hook/"));
    }

    @Test
    void redactsSensitiveQueryParametersOnly() {
        String dingtalk = AlarmLogRedactor.redactUrl(
            "https://oapi.dingtalk.com/robot/send?access_token=SECRET-TOKEN&timestamp=123&sign=SECRET-SIGN&foo=bar");
        assertTrue(dingtalk.contains("access_token=***"));
        assertTrue(dingtalk.contains("sign=***"));
        assertTrue(dingtalk.contains("timestamp=123"));
        assertTrue(dingtalk.contains("foo=bar"));
        assertFalse(dingtalk.contains("SECRET-TOKEN"));
        assertFalse(dingtalk.contains("SECRET-SIGN"));

        String wechat = AlarmLogRedactor.redactUrl(
            "https://qyapi.weixin.qq.com/cgi-bin/webhook/send?key=SECRET-KEY");
        assertFalse(wechat.contains("SECRET-KEY"));
        assertTrue(wechat.contains("key=***"));
    }

    @Test
    void redactsUserInfoAndFragment() {
        String url = AlarmLogRedactor.redactUrl(
            URI.create("https://user:password@example.com:8443/api/v1/hook/SECRET#token-fragment"));
        assertFalse(url.contains("user"));
        assertFalse(url.contains("password"));
        assertFalse(url.contains("SECRET"));
        assertFalse(url.contains("token-fragment"));
        assertTrue(url.startsWith("https://***@example.com:8443"));
    }

    @Test
    void handlesInvalidAndMalformedUrlsWithoutLeaking() {
        assertEquals("<invalid-url>", AlarmLogRedactor.redactUrl("http://[invalid/SECRET"));
        assertEquals("<redacted-url>", AlarmLogRedactor.redactUrl("SOME-SECRET-WITHOUT-SCHEME"));
        assertEquals("<redacted-url>", AlarmLogRedactor.redactUrl("https:///SECRET"));
    }

    @Test
    void redactsSecretsAndTruncatesBodies() {
        assertEquals("", AlarmLogRedactor.redactSecret(null));
        assertEquals("***", AlarmLogRedactor.redactSecret("PAGERDUTY-INTEGRATION-KEY"));
        String body = "x".repeat(AlarmLogRedactor.MAX_BODY_LOG_LENGTH + 10);
        String truncated = AlarmLogRedactor.truncateBody(body);
        assertTrue(truncated.endsWith("...(truncated)"));
        assertTrue(truncated.length() < body.length());
        assertEquals("short", AlarmLogRedactor.truncateBody("short"));
    }
}
