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

package org.apache.skywalking.oap.server.storage.plugin.jdbc;

import java.sql.BatchUpdateException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.skywalking.oap.server.core.storage.SessionCacheCallback;
import org.apache.skywalking.oap.server.library.client.jdbc.hikaricp.JDBCClient;
import org.apache.skywalking.oap.server.library.client.request.PrepareRequest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class BatchSQLExecutorTest {
    private static final String INSERT_SQL = "INSERT INTO test_table (value) VALUES (?)";

    @Mock
    private JDBCClient jdbcClient;

    @Test
    void keepsExecutingLaterBatchesWhenOneBatchIsRejected() throws Exception {
        final Connection connection = mock(Connection.class);
        final PreparedStatement preparedStatement = mock(PreparedStatement.class);
        when(jdbcClient.getConnection()).thenReturn(connection);
        when(connection.prepareStatement(anyString())).thenReturn(preparedStatement);
        when(preparedStatement.executeBatch())
            // The first batch of three rows stores one row, then the database refuses the next value.
            .thenThrow(new BatchUpdateException("value too long for type character varying(250)",
                                                new int[] {1, Statement.EXECUTE_FAILED, Statement.EXECUTE_FAILED}))
            .thenReturn(new int[] {Statement.SUCCESS_NO_INFO, Statement.SUCCESS_NO_INFO, Statement.SUCCESS_NO_INFO})
            .thenReturn(new int[] {Statement.SUCCESS_NO_INFO});

        final AtomicInteger completed = new AtomicInteger();
        final AtomicInteger failed = new AtomicInteger();
        final SessionCacheCallback callback = new SessionCacheCallback(null, null) {
            @Override
            public void onInsertCompleted() {
                completed.incrementAndGet();
            }

            @Override
            public void onUpdateFailure() {
                failed.incrementAndGet();
            }
        };
        final List<PrepareRequest> requests = new ArrayList<>();
        for (int i = 0; i < 7; i++) {
            requests.add(new SQLExecutor(INSERT_SQL, Collections.singletonList("v" + i), callback));
        }

        new BatchSQLExecutor(jdbcClient, requests).invoke(3);

        verify(preparedStatement, times(3)).executeBatch();
        verify(preparedStatement).clearBatch();
        // One row stored before the refusal, three rows from the second batch and one from the third batch.
        assertEquals(5, completed.get());
        // The two refused rows are reported as failures.
        assertEquals(2, failed.get());
    }

    @Test
    void propagatesAFailureThatIsNotARejectedBatch() throws Exception {
        final Connection connection = mock(Connection.class);
        final PreparedStatement preparedStatement = mock(PreparedStatement.class);
        when(jdbcClient.getConnection()).thenReturn(connection);
        when(connection.prepareStatement(anyString())).thenReturn(preparedStatement);
        when(preparedStatement.executeBatch()).thenThrow(new SQLException("connection closed"));

        final List<PrepareRequest> requests = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            requests.add(new SQLExecutor(INSERT_SQL, Collections.singletonList("v" + i), null));
        }

        assertThrows(SQLException.class, () -> new BatchSQLExecutor(jdbcClient, requests).invoke(3));

        verify(preparedStatement, never()).clearBatch();
    }

    @Test
    void notifiesFailedUpdatesInARejectedBatch() throws Exception {
        final String updateSql = "UPDATE test_table SET value = ? WHERE id = ?";
        final Connection connection = mock(Connection.class);
        final PreparedStatement preparedStatement = mock(PreparedStatement.class);
        when(jdbcClient.getConnection()).thenReturn(connection);
        when(connection.prepareStatement(anyString())).thenReturn(preparedStatement);
        when(preparedStatement.executeBatch())
            .thenThrow(new BatchUpdateException("value too long for type character varying(250)",
                                                new int[] {1, Statement.EXECUTE_FAILED}))
            .thenReturn(new int[] {1, 1})
            .thenReturn(new int[] {1});

        final AtomicInteger updateFailures = new AtomicInteger();
        final SessionCacheCallback callback = new SessionCacheCallback(null, null) {
            @Override
            public void onInsertCompleted() {
            }

            @Override
            public void onUpdateFailure() {
                updateFailures.incrementAndGet();
            }
        };
        final List<PrepareRequest> requests = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            requests.add(new SQLExecutor(updateSql, Arrays.asList("v" + i, i), callback));
        }

        new BatchSQLExecutor(jdbcClient, requests).invoke(2);

        verify(preparedStatement, times(3)).executeBatch();
        // The second row of the first batch was refused; the later batches still run.
        assertEquals(1, updateFailures.get());
    }
}
