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

package org.apache.skywalking.oap.server.receiver.aws.firehose;

import com.linecorp.armeria.client.WebClient;
import com.linecorp.armeria.common.HttpHeaderNames;
import com.linecorp.armeria.common.HttpMethod;
import com.linecorp.armeria.common.HttpStatus;
import com.linecorp.armeria.common.MediaType;
import com.linecorp.armeria.common.RequestHeaders;
import com.linecorp.armeria.common.RequestHeadersBuilder;
import com.linecorp.armeria.server.logging.LoggingService;
import io.opentelemetry.proto.collector.metrics.firehose.v0_7.ExportMetricsServiceRequest;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.StringWriter;
import java.lang.reflect.Field;
import java.net.ServerSocket;
import java.util.Base64;
import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.Logger;
import org.apache.logging.log4j.core.appender.WriterAppender;
import org.apache.logging.log4j.core.config.Configurator;
import org.apache.logging.log4j.core.layout.PatternLayout;
import org.apache.skywalking.oap.server.library.module.ModuleManager;
import org.apache.skywalking.oap.server.library.module.ModuleProviderHolder;
import org.apache.skywalking.oap.server.library.module.ModuleServiceHolder;
import org.apache.skywalking.oap.server.receiver.otel.OtelMetricReceiverModule;
import org.apache.skywalking.oap.server.receiver.otel.otlp.OpenTelemetryMetricRequestProcessor;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

public class FirehoseSecretsTest {
    /**
     * Armeria logs a failed request at WARN, with its headers and the parameters of the handler method.
     */
    @Test
    public void shouldNotLogTheAccessKeyOfAFailedRequest() throws Exception {
        final OpenTelemetryMetricRequestProcessor processor = mock(OpenTelemetryMetricRequestProcessor.class);
        doThrow(new IllegalStateException("storage is down")).when(processor).processMetricsRequest(any());
        final int port = startReceiver(processor);

        final Logger logger = (Logger) LogManager.getLogger(LoggingService.class);
        final Level originalLevel = logger.getLevel();
        final StringWriter logs = new StringWriter();
        final WriterAppender appender = WriterAppender.createAppender(
            PatternLayout.newBuilder().withPattern("%level %msg%n%throwable").build(), null, logs, "logs", false, true);
        appender.start();
        logger.addAppender(appender);
        Configurator.setLevel(logger.getName(), Level.WARN);
        try {
            assertEquals(HttpStatus.UNAUTHORIZED, send(port, null));
            assertEquals(HttpStatus.UNAUTHORIZED, send(port, ""));
            assertEquals(HttpStatus.UNAUTHORIZED, send(port, "wrong"));
            assertEquals(HttpStatus.INTERNAL_SERVER_ERROR, send(port, "s3cret-key"));
            // The refused requests are logged as well, so wait for the one with the right key.
            waitFor(logs, ":status=500");
        } finally {
            logger.removeAppender(appender);
            Configurator.setLevel(logger.getName(), originalLevel);
        }

        assertTrue(logs.toString().contains(":status=500"), logs.toString());
        assertTrue(logs.toString().contains("x-amz-firehose-access-key=****"), logs.toString());
        assertTrue(logs.toString().contains("authorization=****"), logs.toString());
        assertFalse(logs.toString().contains("s3cret"), logs.toString());
    }

    private static int startReceiver(final OpenTelemetryMetricRequestProcessor processor) throws Exception {
        final int port;
        try (ServerSocket socket = new ServerSocket(0)) {
            port = socket.getLocalPort();
        }
        final AWSFirehoseReceiverModuleConfig config = new AWSFirehoseReceiverModuleConfig();
        setField(config, "host", "127.0.0.1");
        setField(config, "port", port);
        setField(config, "contextPath", "/");
        setField(config, "firehoseAccessKey", "s3cret-key");

        final ModuleManager manager = mock(ModuleManager.class);
        final ModuleProviderHolder otelReceiver = mock(ModuleProviderHolder.class);
        final ModuleServiceHolder services = mock(ModuleServiceHolder.class);
        when(manager.find(OtelMetricReceiverModule.NAME)).thenReturn(otelReceiver);
        when(otelReceiver.provider()).thenReturn(services);
        when(services.getService(OpenTelemetryMetricRequestProcessor.class)).thenReturn(processor);

        final AWSFirehoseReceiverModuleProvider provider = new AWSFirehoseReceiverModuleProvider();
        provider.newConfigCreator().onInitialized(config);
        provider.setManager(manager);
        provider.prepare();
        provider.start();
        provider.notifyBootCompleted();
        return port;
    }

    private static HttpStatus send(final int port, final String accessKey) throws IOException {
        final ByteArrayOutputStream metrics = new ByteArrayOutputStream();
        ExportMetricsServiceRequest.getDefaultInstance().writeDelimitedTo(metrics);
        final RequestHeadersBuilder headers = RequestHeaders.builder(HttpMethod.POST, "/aws/firehose/metrics")
                                                            .contentType(MediaType.JSON_UTF_8)
                                                            .add(HttpHeaderNames.AUTHORIZATION, "Bearer s3cret-token");
        if (accessKey != null) {
            headers.add("X-Amz-Firehose-Access-Key", accessKey);
        }
        return WebClient.of("http://127.0.0.1:" + port)
                        .execute(
                            headers.build(),
                            "{\"requestId\":\"1\",\"timestamp\":1,\"records\":[{\"data\":\""
                                + Base64.getEncoder().encodeToString(metrics.toByteArray()) + "\"}]}"
                        )
                        .aggregate()
                        .join()
                        .status();
    }

    /**
     * Armeria can write the log after the client has received the response.
     */
    private static void waitFor(final StringWriter logs, final String text) throws InterruptedException {
        final long deadline = System.nanoTime() + 10_000_000_000L;
        while (!logs.toString().contains(text) && System.nanoTime() < deadline) {
            Thread.sleep(20);
        }
    }

    private static void setField(final Object target, final String name, final Object value) throws Exception {
        final Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }
}
