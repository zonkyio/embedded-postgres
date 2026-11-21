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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.IOException;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

public class EmbeddedPostgresTest
{
    @TempDir
    public Path tf;

    @Test
    public void testEmbeddedPg() throws Exception
    {
        try (EmbeddedPostgres pg = EmbeddedPostgres.start();
             Connection c = pg.getPostgresDatabase().getConnection()) {
            Statement s = c.createStatement();
            ResultSet rs = s.executeQuery("SELECT 1");
            assertTrue(rs.next());
            assertEquals(1, rs.getInt(1));
            assertFalse(rs.next());
        }
    }

    @Test
    public void testEmbeddedPgCreationWithNestedDataDirectory() throws Exception
    {
        Path dataDir = Files.createDirectories(tf.resolve("data-dir-parent").resolve("data-dir"));
        try (EmbeddedPostgres pg = EmbeddedPostgres.builder()
                .setDataDirectory(dataDir)
                .setDataDirectoryCustomizer(dd -> {
                    assertEquals(dataDir, dd.toPath());
                    Path pgConfigFile = dd.toPath().resolve("postgresql.conf");
                    assertTrue(Files.isRegularFile(pgConfigFile));
                    try {
                        String pgConfig = new String(Files.readAllBytes(pgConfigFile), StandardCharsets.UTF_8);
                        pgConfig = pgConfig.replaceFirst("#?listen_addresses\\s*=\\s*'localhost'", "listen_addresses = '*'");
                        Files.write(pgConfigFile, pgConfig.getBytes(StandardCharsets.UTF_8));
                    } catch (IOException ioe) {
                        throw new RuntimeException(ioe);
                    }
                })
                .start()) {
            try (Connection connection = pg.getPostgresDatabase().getConnection()) {
                Statement statement = connection.createStatement();
                ResultSet rs = statement.executeQuery("SHOW listen_addresses;");
                rs.next();
                assertEquals("*", rs.getString(1));
            }
        }
    }

    @Test
    public void testMissingBinaries()
    {
        EmbeddedPostgres.Builder builder = EmbeddedPostgres.builder()
                .setPgBinaryResolver((system, machineHardware) -> null);
        assertThrows(PostgresBinariesException.class, builder::start);
    }

    @Test
    public void testFailingBinaryResolver()
    {
        EmbeddedPostgres.Builder builder = EmbeddedPostgres.builder()
                .setPgBinaryResolver((system, machineHardware) -> {
                    throw new IOException("Resolution failed");
                });
        PostgresBinariesException exception = assertThrows(PostgresBinariesException.class, builder::start);
        assertEquals("Resolution failed", exception.getCause().getMessage());
    }

    @Test
    public void testDetectedPortTakenBeforeTheServerBindsItStartsOnAnother() throws Exception {
        try (ServerSocket taken = new ServerSocket(0)) {
            List<Long> detections = new ArrayList<>();
            EmbeddedPostgres.Builder builder = new EmbeddedPostgres.Builder() {
                @Override
                int nextPort() throws IOException {
                    detections.add(System.nanoTime());
                    return detections.size() == 1 ? taken.getLocalPort() : super.nextPort();
                }
            };
            try (EmbeddedPostgres pg = builder.start();
                 Connection connection = pg.getPostgresDatabase().getConnection();
                 Statement statement = connection.createStatement();
                 ResultSet result = statement.executeQuery("SELECT 1")) {
                assertTrue(result.next());
                assertEquals(1, result.getInt(1));
                assertNotEquals(taken.getLocalPort(), pg.getPort());
                assertEquals(2, detections.size());
                // The failed attempt ends when pg_ctl fails, without waiting out the startup wait (10 s by default)
                Duration failedAttempt = Duration.ofNanos(detections.get(1) - detections.get(0));
                assertTrue(failedAttempt.compareTo(Duration.ofSeconds(5)) < 0, "the failed attempt took " + failedAttempt);
            }
        }
    }

    @Test
    public void testDetectedPortServedByAnotherInstanceStartsOnAnotherAndLeavesItRunning() throws Exception {
        try (EmbeddedPostgres other = EmbeddedPostgres.builder().start()) {
            String otherDirectory = dataDirectory(other);
            AtomicInteger detections = new AtomicInteger();
            EmbeddedPostgres.Builder builder = new EmbeddedPostgres.Builder() {
                @Override
                int nextPort() throws IOException {
                    return detections.getAndIncrement() == 0 ? other.getPort() : super.nextPort();
                }
            };
            try (EmbeddedPostgres pg = builder.start()) {
                assertNotEquals(other.getPort(), pg.getPort());
                assertEquals(2, detections.get());
                assertNotEquals(otherDirectory, dataDirectory(pg));
            }
            // The failed attempt did not stop the instance whose server answered on its port
            assertEquals(otherDirectory, dataDirectory(other));
        }
    }

    @Test
    public void testAPortAskedForAndTakenFailsWithoutAnotherAttempt() throws Exception {
        try (ServerSocket taken = new ServerSocket(0)) {
            assertThrows(IOException.class, () -> EmbeddedPostgres.builder()
                    .setPort(taken.getLocalPort())
                    .start());
        }
    }

    @Test
    public void testAStartTimeoutFailsWithoutAnotherAttempt() {
        AtomicInteger detections = new AtomicInteger();
        EmbeddedPostgres.Builder builder = new EmbeddedPostgres.Builder() {
            @Override
            int nextPort() throws IOException {
                detections.incrementAndGet();
                return super.nextPort();
            }
        };
        // The server starts, but the readiness check cannot connect to it: a wait too short for the server to start
        // instead would let it start after close() already tried to stop it, and leave it running
        builder.setConnectConfig("sslmode", "require").setPGStartupWait(Duration.ofSeconds(3));
        IOException e = assertThrows(IOException.class, builder::start);
        assertTrue(e.getMessage().startsWith("Gave up waiting for server to start"), e.getMessage());
        assertEquals(1, detections.get());
    }

    @Test
    public void testAPortAskedForAndServedByAnotherInstanceFailsAndLeavesItRunning() throws Exception {
        InetAddress probed = partiallyBindableLoopback();
        try (EmbeddedPostgres other = startOnOneAddress(probed)) {
            String otherDirectory = dataDirectory(other);
            // The new server binds the other loopback address and starts, but the readiness check reaches the other one
            IOException e = assertThrows(IOException.class, () -> EmbeddedPostgres.builder().setPort(other.getPort()).start());
            assertTrue(e.getMessage().contains("is served by another cluster"), e.getMessage());
            assertEquals(otherDirectory, dataDirectory(other));
            assertFalse(accepts(otherLoopback(probed), other.getPort()), "the failed instance's server is still running");
        }
    }

    @Test
    public void testDetectedPortServedByAnotherInstanceOnOneAddressStartsOnAnother() throws Exception {
        InetAddress probed = partiallyBindableLoopback();
        try (EmbeddedPostgres other = startOnOneAddress(probed)) {
            String otherDirectory = dataDirectory(other);
            AtomicInteger detections = new AtomicInteger();
            EmbeddedPostgres.Builder builder = new EmbeddedPostgres.Builder() {
                @Override
                int nextPort() throws IOException {
                    return detections.getAndIncrement() == 0 ? other.getPort() : super.nextPort();
                }
            };
            try (EmbeddedPostgres pg = builder.start()) {
                assertNotEquals(other.getPort(), pg.getPort());
                assertEquals(2, detections.get());
                assertNotEquals(otherDirectory, dataDirectory(pg));
            }
            assertEquals(otherDirectory, dataDirectory(other));
            assertFalse(accepts(otherLoopback(probed), other.getPort()), "the failed attempt's server is still running");
        }
    }

    /**
     * Its unix socket goes to its own directory: one in the default directory would keep a second server on the same
     * port from starting at all, as its socket lock file would already exist.
     */
    private EmbeddedPostgres startOnOneAddress(InetAddress address) throws IOException {
        return EmbeddedPostgres.builder()
                .setServerConfig("listen_addresses", address.getHostAddress())
                .setServerConfig("unix_socket_directories", tf.toString())
                .start();
    }

    /**
     * The loopback address the readiness check connects to. Another instance listening on it alone leaves the other
     * loopback address free, so a second server on the same port starts and only the data directory check can fail it.
     */
    private static InetAddress partiallyBindableLoopback() throws IOException {
        InetAddress probed = InetAddress.getLoopbackAddress();
        assumeTrue(probed.equals(InetAddress.getByName("localhost")), "the probe and JDBC connect to different loopback addresses");
        try (ServerSocket ignored = new ServerSocket(0, 1, otherLoopback(probed))) {
            return probed;
        } catch (IOException e) {
            assumeTrue(false, "no " + otherLoopback(probed) + " loopback address: " + e);
            throw e;
        }
    }

    private static InetAddress otherLoopback(InetAddress loopback) throws IOException {
        return InetAddress.getByName(loopback instanceof Inet4Address ? "::1" : "127.0.0.1");
    }

    private static boolean accepts(InetAddress address, int port) {
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress(address, port), 500);
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    private static String dataDirectory(EmbeddedPostgres pg) throws Exception {
        try (Connection connection = pg.getPostgresDatabase().getConnection();
             Statement statement = connection.createStatement();
             ResultSet result = statement.executeQuery("SHOW data_directory")) {
            assertTrue(result.next());
            return result.getString(1);
        }
    }
}
