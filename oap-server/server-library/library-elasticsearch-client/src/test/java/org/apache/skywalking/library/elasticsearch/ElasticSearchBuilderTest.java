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

package org.apache.skywalking.library.elasticsearch;

import com.linecorp.armeria.common.util.EventLoopGroups;
import io.netty.channel.EventLoopGroup;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.MockedStatic;
import org.mockito.Mockito;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

public class ElasticSearchBuilderTest {
    @Test
    public void shouldCloseTheEventLoopsWhenAStoreCannotBeLoaded(@TempDir Path directory) throws IOException {
        final Path trustStore = directory.resolve("trust.p12");
        Files.write(trustStore, "not a trust store".getBytes(StandardCharsets.UTF_8));
        final EventLoopGroup workerGroup = EventLoopGroups.newEventLoopGroup(1);

        // Replace only the group of the builder. Armeria makes the group that the whole JVM shares with another overload.
        try (MockedStatic<EventLoopGroups> ignored = Mockito.mockStatic(
            EventLoopGroups.class, invocation -> "newEventLoopGroup".equals(invocation.getMethod().getName())
                && invocation.getArguments().length == 1
                ? workerGroup
                : invocation.callRealMethod())) {
            final ElasticSearchBuilder builder = ElasticSearch.builder()
                                                              .endpoints("127.0.0.1:9200")
                                                              .protocol("https")
                                                              .numHttpClientThread(1)
                                                              .trustStorePath(trustStore.toString())
                                                              .trustStorePass("password");
            assertThrows(RuntimeException.class, builder::build);

            assertTrue(workerGroup.isShuttingDown());
        } finally {
            workerGroup.shutdownGracefully();
        }
    }
}
