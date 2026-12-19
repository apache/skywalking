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
            "https://hooks.slack.com/services/T123/B456/secretToken");
        assertEquals("https://hooks.slack.com/services/***/***/***", slack);

        String discord = AlarmLogRedactor.redactUrl(
            "https://discord.com/api/webhooks/123456789/DISCORD-SECRET-TOKEN");
        assertEquals("https://discord.com/api/webhooks/123456789/***", discord);

        String feishu = AlarmLogRedactor.redactUrl(
            "https://open.feishu.cn/open-apis/bot/v2/hook/secret-uuid-token");
        assertEquals("https://open.feishu.cn/open-apis/bot/v2/hook/***", feishu);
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
    void keepsOrdinaryPathsReadable() {
        assertEquals(
            "http://gw.internal/team-a/alert",
            AlarmLogRedactor.redactUrl("http://gw.internal/team-a/alert"));
        assertEquals(
            "https://events.pagerduty.com/v2/enqueue",
            AlarmLogRedactor.redactUrl("https://events.pagerduty.com/v2/enqueue"));
        assertEquals(
            "https://open.welink.huaweicloud.com/api/auth/v2/tickets",
            AlarmLogRedactor.redactUrl("https://open.welink.huaweicloud.com/api/auth/v2/tickets"));
        assertEquals(
            "https://open.welink.huaweicloud.com/api/welinkim/v1/im-service/chat/group-chat",
            AlarmLogRedactor.redactUrl(
                "https://open.welink.huaweicloud.com/api/welinkim/v1/im-service/chat/group-chat"));
    }

    @Test
    void redactsUserInfoAndFragment() {
        String url = AlarmLogRedactor.redactUrl(
            URI.create("https://user:password@example.com:8443/api/v1/hook/team-a#token-fragment"));
        assertEquals("https://***@example.com:8443/api/v1/hook/team-a#***", url);
        assertFalse(url.contains("user"));
        assertFalse(url.contains("password"));
        assertFalse(url.contains("token-fragment"));
    }

    @Test
    void redactsGenericHighEntropyPathTokensOnly() {
        String uuid = AlarmLogRedactor.redactUrl(
            "https://hooks.example.com/api/v1/hook/123e4567-e89b-12d3-a456-426614174000");
        assertEquals("https://hooks.example.com/api/v1/hook/***", uuid);

        String opaqueToken = AlarmLogRedactor.redactUrl(
            "https://hooks.example.com/notify/AbCdEf1234567890XyZa9876543210");
        assertEquals("https://hooks.example.com/notify/***", opaqueToken);

        String descriptivePath = "https://hooks.example.com/team-a-2026-12-19-release-1";
        assertEquals(descriptivePath, AlarmLogRedactor.redactUrl(descriptivePath));

        String numericPath = "https://hooks.example.com/notify/12345678901234567890123456";
        assertEquals(numericPath, AlarmLogRedactor.redactUrl(numericPath));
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
