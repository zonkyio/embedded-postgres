/*
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.zonky.test.db.postgres.embedded;

import static java.util.Collections.emptyMap;
import static java.util.Collections.singletonList;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.function.Consumer;

import javax.sql.DataSource;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

@DisabledOnOs(OS.WINDOWS)
public class UnixSocketTest
{
    @TempDir
    public Path tempDir;

    @Test
    public void testUnixSocketConnection() throws Exception
    {
        Path socketDirectory = tempDir.resolve("socket");
        try (EmbeddedPostgres pg = EmbeddedPostgres.builder().setUnixSocketDirectory(socketDirectory).start()) {
            assertTrue(Files.exists(socketDirectory.resolve(".s.PGSQL." + pg.getPort())));
            assertUnixSocketConnection(pg.getPostgresDatabase());

            try (Connection connection = DriverManager.getConnection(pg.getJdbcUrl("postgres", "postgres"))) {
                assertUnixSocketConnection(connection);
            }

            try (Connection connection = pg.getPostgresDatabase().getConnection();
                 Statement statement = connection.createStatement();
                 ResultSet resultSet = statement.executeQuery("SHOW listen_addresses")) {
                assertTrue(resultSet.next());
                assertEquals("", resultSet.getString(1));
            }
        }
    }

    @Test
    public void testMultipleInstancesInSameSocketDirectory() throws Exception
    {
        Path socketDirectory = tempDir.resolve("shared");
        try (EmbeddedPostgres pg1 = EmbeddedPostgres.builder().setUnixSocketDirectory(socketDirectory).start();
             EmbeddedPostgres pg2 = EmbeddedPostgres.builder().setUnixSocketDirectory(socketDirectory).start()) {
            assertNotEquals(pg1.getPort(), pg2.getPort());
            assertUnixSocketConnection(pg1.getPostgresDatabase());
            assertUnixSocketConnection(pg2.getPostgresDatabase());
        }
    }

    @Test
    public void testParallelStartInSameSocketDirectory() throws Exception
    {
        Path socketDirectory = tempDir.resolve("parallel");
        ExecutorService executor = Executors.newFixedThreadPool(3);
        try {
            List<Future<EmbeddedPostgres>> futures = new ArrayList<>();
            for (int i = 0; i < 3; i++) {
                futures.add(executor.submit(() -> EmbeddedPostgres.builder().setUnixSocketDirectory(socketDirectory).start()));
            }
            for (Future<EmbeddedPostgres> future : futures) {
                try (EmbeddedPostgres pg = future.get()) {
                    assertUnixSocketConnection(pg.getPostgresDatabase());
                }
            }
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    public void testCustomSocketFactoryIsKeptWhenPropertiesArePassedExplicitly() throws Exception
    {
        try (EmbeddedPostgres pg = EmbeddedPostgres.builder()
                .setUnixSocketDirectory(tempDir.resolve("custom"))
                .setConnectConfig("socketFactory", "org.newsclub.net.unix.AFUNIXSocketFactory$FactoryArg")
                .start()) {
            assertUnixSocketConnection(pg.getDatabase("postgres", "postgres", emptyMap()));
        }
    }

    @Test
    public void testPreparedDatabaseViaUnixSocket() throws Exception
    {
        Path socketDirectory = tempDir.resolve("prepared");
        Consumer<EmbeddedPostgres.Builder> customizer = builder -> builder.setUnixSocketDirectory(socketDirectory);
        PreparedDbProvider provider = PreparedDbProvider.forPreparer(ds -> {}, singletonList(customizer));

        assertUnixSocketConnection(provider.createDataSource());
    }

    @Test
    public void testTooLongSocketPath()
    {
        Path socketDirectory = tempDir.resolve(new String(new char[100]).replace('\0', 'x'));
        EmbeddedPostgres.Builder builder = EmbeddedPostgres.builder().setUnixSocketDirectory(socketDirectory);
        assertThrows(IllegalArgumentException.class, builder::start);
    }

    @Test
    public void testInvalidSocketDirectory()
    {
        EmbeddedPostgres.Builder builder = EmbeddedPostgres.builder().setUnixSocketDirectory(tempDir.resolve("a,b"));
        assertThrows(IllegalArgumentException.class, builder::start);
    }

    private static void assertUnixSocketConnection(DataSource dataSource) throws SQLException
    {
        try (Connection connection = dataSource.getConnection()) {
            assertUnixSocketConnection(connection);
        }
    }

    private static void assertUnixSocketConnection(Connection connection) throws SQLException
    {
        try (Statement statement = connection.createStatement();
             ResultSet resultSet = statement.executeQuery("SELECT inet_server_addr()")) {
            assertTrue(resultSet.next());
            // the server address is null for connections that are not made via TCP/IP
            assertNull(resultSet.getString(1));
        }
    }
}
