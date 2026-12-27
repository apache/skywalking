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
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AlarmLogRedactorTest {

    @Test
    void keepsOnlySchemeHostAndOptionalPort() {
        assertEquals(
            "https://hooks.slack.com",
            AlarmLogRedactor.redactUrl("https://hooks.slack.com/services/T123/B456/secretToken"));
        assertEquals(
            "https://discord.com",
            AlarmLogRedactor.redactUrl("https://discord.com/api/webhooks/123456789/DISCORD-SECRET-TOKEN"));
        assertEquals(
            "https://open.feishu.cn",
            AlarmLogRedactor.redactUrl("https://open.feishu.cn/open-apis/bot/v2/hook/secret-uuid-token"));
        assertEquals(
            "https://api.telegram.org",
            AlarmLogRedactor.redactUrl("https://api.telegram.org/bot123456:ABC-DEF1234/sendMessage"));
        assertEquals(
            "https://hooks.zapier.com",
            AlarmLogRedactor.redactUrl("https://hooks.zapier.com/hooks/catch/12345/abcdef/"));
        assertEquals(
            "https://oapi.dingtalk.com",
            AlarmLogRedactor.redactUrl(
                "https://oapi.dingtalk.com/robot/send?access_token=SECRET-TOKEN&sign=SECRET-SIGN&pwd=SECRET"));
        assertEquals(
            "https://gw.internal:8443",
            AlarmLogRedactor.redactUrl(
                URI.create("https://user:password@gw.internal:8443/services/alerting/v1/receive?pwd=secret#frag")));
    }

    @Test
    void handlesNullAndMalformedUrlsWithoutLeaking() {
        assertNull(AlarmLogRedactor.redactUrl((String) null));
        assertNull(AlarmLogRedactor.redactUrl((URI) null));
        assertEquals("<invalid-url>", AlarmLogRedactor.redactUrl("https://hooks.slack.com/services/T1/B2/SECRET "));
        assertEquals("<invalid-url>", AlarmLogRedactor.redactUrl("http://[invalid/SECRET"));
        assertEquals(
            "<redacted-url>",
            AlarmLogRedactor.redactUrl("https://my_hook.internal/services/T1/B2/SECRET"));
        assertEquals("<redacted-url>", AlarmLogRedactor.redactUrl("SOME-SECRET-WITHOUT-SCHEME"));
        assertEquals("<redacted-url>", AlarmLogRedactor.redactUrl("https:///SECRET"));
    }

    @Test
    void truncatesLongResponseBodies() {
        String body = "x".repeat(AlarmLogRedactor.MAX_BODY_LOG_LENGTH + 10);
        String truncated = AlarmLogRedactor.truncateBody(body);
        assertTrue(truncated.endsWith("...(truncated)"));
        assertEquals(AlarmLogRedactor.MAX_BODY_LOG_LENGTH, truncated.length());
        assertEquals("short", AlarmLogRedactor.truncateBody("short"));
        assertNull(AlarmLogRedactor.truncateBody(null));
    }
}
