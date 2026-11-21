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

import io.zonky.test.db.postgres.util.LinuxUtils;
import org.apache.commons.codec.binary.Hex;
import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream;
import org.apache.commons.io.FileUtils;
import org.apache.commons.io.IOUtils;
import org.apache.commons.io.output.ByteArrayOutputStream;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.SystemUtils;
import org.apache.commons.lang3.time.StopWatch;
import org.postgresql.ds.PGSimpleDataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.tukaani.xz.XZInputStream;

import javax.sql.DataSource;
import java.io.ByteArrayInputStream;
import java.io.Closeable;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UnsupportedEncodingException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URLEncoder;
import java.nio.ByteBuffer;
import java.nio.channels.AsynchronousFileChannel;
import java.nio.channels.Channel;
import java.nio.channels.CompletionHandler;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Map.Entry;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Phaser;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;
import java.util.stream.Stream;

import static java.nio.file.StandardOpenOption.CREATE;
import static java.nio.file.StandardOpenOption.WRITE;
import static java.util.Collections.unmodifiableMap;

@SuppressWarnings("PMD.AvoidDuplicateLiterals") // "postgres"
public class EmbeddedPostgres implements Closeable
{
    private static final Logger LOG = LoggerFactory.getLogger(EmbeddedPostgres.class);
    private static final String JDBC_FORMAT = "jdbc:postgresql://localhost:%s/%s?user=%s";

    private static final String PG_STOP_MODE = "fast";
    private static final String PG_STOP_WAIT_S = "5";
    private static final String PG_SUPERUSER = "postgres";
    private static final Duration DEFAULT_PG_STARTUP_WAIT = Duration.ofSeconds(10);
    private static final String LOCK_FILE_NAME = "epg-lock";
    private static final int START_ATTEMPTS = 3;
    private static final String UNIX_SOCKET_FACTORY = "org.newsclub.net.unix.AFUNIXSocketFactory$FactoryArg";
    // sun_path is 104 bytes on macOS and 108 bytes on Linux, including the terminating NUL
    private static final int MAX_UNIX_SOCKET_PATH_LENGTH = SystemUtils.IS_OS_MAC_OSX ? 103 : 107;

    private final File pgDir;

    private final Duration pgStartupWait;
    private final File dataDirectory, lockFile;
    private final UUID instanceId = UUID.randomUUID();
    private final PortChooser portChooser;
    private int port;
    private final boolean unixSocket;
    private final AtomicBoolean started = new AtomicBoolean();
    private final AtomicBoolean closed = new AtomicBoolean();

    private final Map<String, String> postgresConfig;
    private final Map<String, String> localeConfig;
    private final Map<String, String> connectConfig;
    // Connection properties required to reach the server at all, e.g. the unix socket settings.
    // Applied to every data source and JDBC URL, unlike connectConfig, which callers may replace.
    private final Map<String, String> transportConfig = new HashMap<>();

    private volatile FileOutputStream lockStream;
    private volatile FileLock lock;
    private final boolean cleanDataDirectory;
    private final boolean registerShutdownHook;

    private final ProcessBuilder.Redirect errorRedirector;
    private final ProcessBuilder.Redirect outputRedirector;
    private final Process process;

    EmbeddedPostgres(File parentDirectory, File dataDirectory, boolean cleanDataDirectory, boolean registerShutdownHook,
        Map<String, String> postgresConfig, Map<String, String> localeConfig, int port, Map<String, String> connectConfig,
        PgBinaryResolver pgBinaryResolver, ProcessBuilder.Redirect errorRedirector, ProcessBuilder.Redirect outputRedirector) throws IOException
    {
        this(parentDirectory, dataDirectory, cleanDataDirectory, registerShutdownHook, postgresConfig, localeConfig, port, connectConfig,
                pgBinaryResolver, errorRedirector, outputRedirector, DEFAULT_PG_STARTUP_WAIT, null, null, EmbeddedPostgres::detectPort, null);
    }

    EmbeddedPostgres(File parentDirectory, File dataDirectory, boolean cleanDataDirectory, boolean registerShutdownHook,
                     Map<String, String> postgresConfig, Map<String, String> localeConfig, int port, Map<String, String> connectConfig,
                     PgBinaryResolver pgBinaryResolver, ProcessBuilder.Redirect errorRedirector,
                     ProcessBuilder.Redirect outputRedirector, Duration pgStartupWait,
                     File overrideWorkingDirectory, Consumer<File> dataDirectoryCustomizer, PortChooser portChooser,
                     File unixSocketDirectory) throws IOException
    {
        this.cleanDataDirectory = cleanDataDirectory;
        this.registerShutdownHook = registerShutdownHook;
        this.postgresConfig = new HashMap<>(postgresConfig);
        this.localeConfig = new HashMap<>(localeConfig);
        this.connectConfig = new HashMap<>(connectConfig);
        this.port = port;
        this.portChooser = portChooser;
        this.unixSocket = unixSocketDirectory != null;
        if (unixSocket) {
            configureUnixSocket(unixSocketDirectory.getAbsoluteFile());
        }
        this.pgDir = prepareBinaries(pgBinaryResolver, overrideWorkingDirectory);
        this.errorRedirector = errorRedirector;
        this.outputRedirector = outputRedirector;
        this.pgStartupWait = pgStartupWait;
        Objects.requireNonNull(this.pgStartupWait, "Wait time cannot be null");

        if (parentDirectory != null) {
            mkdirs(parentDirectory);
            cleanOldDataDirectories(parentDirectory);
            if (dataDirectory != null) {
                this.dataDirectory = dataDirectory;
            } else {
                this.dataDirectory = new File(parentDirectory, instanceId.toString());
            }
        } else {
            this.dataDirectory = dataDirectory;
        }
        if (this.dataDirectory == null) {
            throw new IllegalArgumentException("no data directory");
        }
        LOG.trace("{} postgres data directory is {}", instanceId, this.dataDirectory);
        mkdirs(this.dataDirectory);

        lockFile = new File(this.dataDirectory, LOCK_FILE_NAME);

        if (cleanDataDirectory || !new File(dataDirectory, "postgresql.conf").exists()) {
            initdb();
        }

        lock();

        if (dataDirectoryCustomizer != null) {
            dataDirectoryCustomizer.accept(dataDirectory);
        }

        try {
            this.process = startPostmaster();
        } catch (IOException | RuntimeException e) {
            close();
            throw e;
        }
    }

    public Process getProcess() {
    	return this.process;
    }

    public DataSource getTemplateDatabase()
    {
        return getDatabase("postgres", "template1");
    }

    public DataSource getTemplateDatabase(Map<String, String> properties)
    {
        return getDatabase("postgres", "template1", properties);
    }

    public DataSource getPostgresDatabase() {
        return getDatabase("postgres", "postgres");
    }

    public DataSource getPostgresDatabase(Map<String, String> properties)
    {
        return getDatabase("postgres", "postgres", properties);
    }

    public DataSource getDatabase(String userName, String dbName) {
        return getDatabase(userName, dbName, connectConfig);
    }

    public DataSource getDatabase(String userName, String dbName, Map<String, String> properties)
    {
        final PGSimpleDataSource ds = new PGSimpleDataSource();
        ds.setServerName("localhost");
        ds.setPortNumber(port);
        ds.setDatabaseName(dbName);
        ds.setUser(userName);

        final Map<String, String> connectionProperties = new HashMap<>(transportConfig);
        connectionProperties.putAll(properties);
        connectionProperties.forEach((propertyKey, propertyValue) -> {
            try {
                ds.setProperty(propertyKey, propertyValue);
            } catch (SQLException e) {
                throw new RuntimeException(e);
            }
        });
        return ds;
    }

    public String getJdbcUrl(String userName, String dbName)
    {
        final StringBuilder url = new StringBuilder(String.format(JDBC_FORMAT, port, dbName, userName));
        transportConfig.forEach((key, value) -> url.append('&').append(key).append('=').append(urlEncode(value)));
        return url.toString();
    }

    public int getPort()
    {
        return port;
    }

    /**
     * Returns the connection properties, including those required for connecting via a unix socket.
     */
    Map<String, String> getConnectionProperties()
    {
        final Map<String, String> connectionProperties = new HashMap<>(transportConfig);
        connectionProperties.putAll(connectConfig);
        return unmodifiableMap(connectionProperties);
    }

    private void configureUnixSocket(File socketDirectory)
    {
        if (SystemUtils.IS_OS_WINDOWS) {
            throw new UnsupportedOperationException("Unix socket connections are not supported on Windows");
        }
        final File socketFile = new File(socketDirectory, ".s.PGSQL." + port);
        if (socketFile.getPath().getBytes(StandardCharsets.UTF_8).length > MAX_UNIX_SOCKET_PATH_LENGTH) {
            throw new IllegalArgumentException(String.format(
                    "Unix socket path '%s' is too long, it must not exceed %d bytes", socketFile, MAX_UNIX_SOCKET_PATH_LENGTH));
        }
        // quotes would break the shell quoting below, a comma separates directories in unix_socket_directories
        if (StringUtils.containsAny(socketDirectory.getPath(), '\'', '"', ',')) {
            throw new IllegalArgumentException(String.format(
                    "Unix socket directory '%s' must not contain quotes or commas", socketDirectory));
        }
        mkdirs(socketDirectory);

        // pg_ctl passes the options to the postgres process through a shell, which removes the quotes
        postgresConfig.put("listen_addresses", "''");
        postgresConfig.put("unix_socket_directories", "'" + socketDirectory.getPath() + "'");

        final String socketFactory = connectConfig.get("socketFactory");
        if (socketFactory != null) {
            transportConfig.put("socketFactory", socketFactory);
        } else {
            try {
                Class.forName(UNIX_SOCKET_FACTORY, false, EmbeddedPostgres.class.getClassLoader());
            } catch (ClassNotFoundException e) {
                throw new IllegalStateException("Unix socket connections require the junixsocket library, " +
                        "add the 'com.kohlschutter.junixsocket:junixsocket-core' dependency", e);
            }
            transportConfig.put("socketFactory", UNIX_SOCKET_FACTORY);
        }
        transportConfig.put("socketFactoryArg", socketFile.getPath());
    }

    /**
     * Returns a random port whose socket is not in use in the given directory. Unlike {@link #detectPort()},
     * it does not use the network. The port is random, so that databases starting in parallel do not choose the same one.
     */
    private static int detectUnixSocketPort(File socketDirectory)
    {
        int port;
        do {
            port = ThreadLocalRandom.current().nextInt(49152, 65536);
        } while (new File(socketDirectory, ".s.PGSQL." + port + ".lock").exists());
        return port;
    }

    private static String urlEncode(String value)
    {
        try {
            return URLEncoder.encode(value, StandardCharsets.UTF_8.name());
        } catch (UnsupportedEncodingException e) {
            throw new IllegalStateException(e);
        }
    }

    private static int detectPort() throws IOException
    {
        try (ServerSocket socket = new ServerSocket(0)) {
            while (!socket.isBound()) {
                Thread.sleep(50);
            }
            return socket.getLocalPort();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Thread interrupted", e);
        }
    }

    private void lock() throws IOException
    {
        lockStream = new FileOutputStream(lockFile);
        if ((lock = lockStream.getChannel().tryLock()) == null) {
            throw new IllegalStateException("could not lock " + lockFile);
        }
    }

    private void initdb()
    {
        final StopWatch watch = new StopWatch();
        watch.start();
        List<String> args = new ArrayList<>();
        args.addAll(Arrays.asList(
                "-A", "trust", "-U", PG_SUPERUSER,
                "-D", dataDirectory.getPath(), "-E", "UTF-8"));
        args.addAll(createLocaleOptions());
        system(INIT_DB, args);
        LOG.info("{} initdb completed in {}", instanceId, watch);
    }

    private Process startPostmaster() throws IOException
    {
        final StopWatch watch = new StopWatch();
        watch.start();
        if (started.getAndSet(true)) {
            throw new IllegalStateException("Postmaster already started");
        }

        // A chosen port is only free until the server binds it, and something else can take it in between: then the
        // server is started again, on the same data directory, on another port. A port set by the caller is not changed.
        final boolean choosePort = port == 0;
        Process pgCtl;
        for (int attempt = 1; ; attempt++) {
            if (choosePort) {
                port = portChooser.choosePort();
            }
            pgCtl = startPgCtl();
            try {
                waitForServerStartup(watch, pgCtl);
                break;
            } catch (StartFailedException e) {
                if (!choosePort || attempt == START_ATTEMPTS) {
                    throw e;
                }
                LOG.warn("{} server did not start on port {} ({}), starting again on another", instanceId, port, e.getMessage());
                try {
                    pgCtl(dataDirectory, "stop");
                } catch (RuntimeException stopFailure) {
                    LOG.trace("No server to stop", stopFailure);
                }
            }
        }

        if (registerShutdownHook) {
            Runtime.getRuntime().addShutdownHook(newCloserThread());
        }
        return pgCtl;
    }

    private Process startPgCtl() throws IOException
    {
        final List<String> args = new ArrayList<>();
        args.addAll(Arrays.asList(
                "-D", dataDirectory.getPath(),
                "-o", String.join(" ", createInitOptions()),
                // pg_ctl must outlast the wait loop: its own timeout is a failure, and failures are retried
                "-t", Long.toString(pgStartupWait.getSeconds() + 1),
                "-w", "start"
        ));

        final ProcessBuilder builder = new ProcessBuilder();
        PG_CTL.applyTo(builder, args);

        builder.redirectErrorStream(true);
        builder.redirectError(errorRedirector);
        builder.redirectOutput(outputRedirector);
        final Process postmaster = builder.start();

        if (outputRedirector.type() == ProcessBuilder.Redirect.Type.PIPE) {
            ProcessOutputLogger.logOutput(LOG, postmaster, POSTGRES.processName());
        }

        LOG.info("{} postmaster started as {} on port {}.  Waiting up to {} for server startup to finish.", instanceId, postmaster.toString(), port, pgStartupWait);
        return postmaster;
    }

    private List<String> createInitOptions()
    {
        final List<String> initOptions = new ArrayList<>();
        initOptions.addAll(Arrays.asList(
                "-p", Integer.toString(port),
                "-F"));

        for (final Entry<String, String> config : postgresConfig.entrySet())
        {
            initOptions.add("-c");
            initOptions.add(config.getKey() + "=" + config.getValue());
        }

        return initOptions;
    }

    private List<String> createLocaleOptions()
    {
        final List<String> localeOptions = new ArrayList<>();
        for (final Entry<String, String> config : localeConfig.entrySet()) {
            localeOptions.add(String.format("--%s=%s", config.getKey(), config.getValue()));
        }
        return localeOptions;
    }

    private void waitForServerStartup(StopWatch watch, Process pgCtl) throws IOException
    {
        Throwable lastCause = null;
        final long start = System.nanoTime();
        final long maxWaitNs = TimeUnit.NANOSECONDS.convert(pgStartupWait.toMillis(), TimeUnit.MILLISECONDS);
        while (System.nanoTime() - start < maxWaitNs) {
            if (!pgCtl.isAlive() && pgCtl.exitValue() != 0) {
                throw new StartFailedException("pg_ctl failed with exit code " + pgCtl.exitValue());
            }
            // pg_ctl -w start exits once the server is ready, or once it failed, as on a taken port. Until then a
            // connection can reach whatever else listens on the port, and wait seconds for an answer that never comes.
            if (!pgCtl.isAlive()) {
                try {
                    verifyReady();
                    LOG.info("{} postmaster startup finished in {}", instanceId, watch);
                    return;
                } catch (final SQLException e) {
                    lastCause = e;
                    LOG.trace("While waiting for server startup", e);
                }
            }

            try {
                Thread.sleep(100);
            } catch (final InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
        throw new IOException("Gave up waiting for server to start after " + pgStartupWait.toMillis() + "ms", lastCause);
    }

    /**
     * The server answering on this instance's port must also serve its data directory: the postmaster starts when it
     * can bind any of its addresses, so another instance's server can still answer on the one connected to. Using it
     * would run against another cluster, and closing this instance would not stop it.
     */
    private void verifyReady() throws SQLException, IOException
    {
        if (!unixSocket) {
            final InetAddress localhost = InetAddress.getLoopbackAddress();
            try (Socket sock = new Socket()) {
                sock.setSoTimeout((int) Duration.ofMillis(500).toMillis());
                sock.connect(new InetSocketAddress(localhost, port), (int) Duration.ofMillis(500).toMillis());
            } catch (final IOException e) {
                throw new SQLException("connect failed", e);
            }
        }
        final String served;
        try (Connection c = getPostgresDatabase().getConnection() ;
                Statement s = c.createStatement() ;
                ResultSet rs = s.executeQuery("SELECT 1, current_setting('data_directory')"))
        {
            if (!rs.next()) {
                throw new IllegalStateException("expecting single row");
            }
            if (1 != rs.getInt(1)) {
                throw new IllegalStateException("expecting 1");
            }
            served = rs.getString(2);
            if (rs.next()) {
                throw new IllegalStateException("expecting single row");
            }
        }
        if (!new File(served).getCanonicalFile().equals(dataDirectory.getCanonicalFile())) {
            throw new StartFailedException("Port " + port + " is served by another cluster, of data directory " + served + ", not " + dataDirectory);
        }
    }

    private Thread newCloserThread()
    {
        final Thread closeThread = new Thread(new Runnable() {
            @Override
            public void run()
            {
                try {
                    EmbeddedPostgres.this.close();
                }
                catch (IOException ex) {
                    LOG.error("Unexpected IOException from Closeables.close", ex);
                }
            }
        });
        closeThread.setName("postgres-" + instanceId + "-closer");
        return closeThread;
    }

    @Override
    public void close() throws IOException
    {
        if (closed.getAndSet(true)) {
            return;
        }
        final StopWatch watch = new StopWatch();
        watch.start();
        try {
            pgCtl(dataDirectory, "stop");
            LOG.info("{} shut down postmaster in {}", instanceId, watch);
        } catch (final Exception e) {
            LOG.error("Could not stop postmaster " + instanceId, e);
        }
        if (lock != null) {
            lock.release();
        }
        try {
            lockStream.close();
        } catch (IOException e) {
            LOG.error("while closing lockStream", e);
        }

        if (cleanDataDirectory && System.getProperty("ot.epg.no-cleanup") == null) {
            try {
                FileUtils.deleteDirectory(dataDirectory);
            } catch (IOException e) {
                LOG.error("Could not clean up directory {}", dataDirectory.getAbsolutePath());
            }
        } else {
            LOG.info("Did not clean up directory {}", dataDirectory.getAbsolutePath());
        }
    }

    private void pgCtl(File dir, String action)
    {
        final List<String> args = new ArrayList<>();
        args.addAll(Arrays.asList(
                "-D", dir.getPath(), action,
                "-m", PG_STOP_MODE, "-t",
                PG_STOP_WAIT_S, "-w"
        ));
        system(PG_CTL, args);
    }

    private void cleanOldDataDirectories(File parentDirectory)
    {
        final File[] children = parentDirectory.listFiles();
        if (children == null) {
            return;
        }
        for (final File dir : children)
        {
            if (!dir.isDirectory()) {
                continue;
            }

            final File lockFile = new File(dir, LOCK_FILE_NAME);
            final boolean isTooNew = System.currentTimeMillis() - lockFile.lastModified() < 10 * 60 * 1000;
            if (!lockFile.exists() || isTooNew) {
                continue;
            }
            try (FileOutputStream fos = new FileOutputStream(lockFile);
                 FileLock lock = fos.getChannel().tryLock()) {
                if (lock != null) {
                    LOG.info("Found stale data directory {}", dir);
                    if (new File(dir, "postmaster.pid").exists()) {
                        try {
                            pgCtl(dir, "stop");
                            LOG.info("Shut down orphaned postmaster!");
                        } catch (Exception e) {
                            if (LOG.isDebugEnabled()) {
                                LOG.warn("Failed to stop postmaster " + dir, e);
                            } else {
                                LOG.warn("Failed to stop postmaster " + dir + ": " + e.getMessage());
                            }
                        }
                    }
                    FileUtils.deleteDirectory(dir);
                }
            } catch (final OverlappingFileLockException e) {
                // The directory belongs to another instance in this VM.
                LOG.trace("While cleaning old data directories", e);
            } catch (final Exception e) {
                LOG.warn("While cleaning old data directories", e);
            }
        }
    }

    private static File getWorkingDirectory()
    {
        final File tempWorkingDirectory = new File(System.getProperty("java.io.tmpdir"), "embedded-pg");
        return new File(System.getProperty("ot.epg.working-dir", tempWorkingDirectory.getPath()));
    }

    public static EmbeddedPostgres start() throws IOException
    {
        return builder().start();
    }

    public static EmbeddedPostgres.Builder builder()
    {
        return new Builder();
    }

    public static class Builder
    {
        private final File parentDirectory = getWorkingDirectory();
        private File overrideWorkingDirectory;
        private File builderDataDirectory;
        private final Map<String, String> config = new HashMap<>();
        private final Map<String, String> localeConfig = new HashMap<>();
        private boolean builderCleanDataDirectory = true;
        private boolean builderRegisterShutdownHook = true;
        private int builderPort = 0;
        private final Map<String, String> connectConfig = new HashMap<>();
        private PgBinaryResolver pgBinaryResolver = DefaultPostgresBinaryResolver.INSTANCE;
        private Duration pgStartupWait = DEFAULT_PG_STARTUP_WAIT;
        private Consumer<File> dataDirectoryCustomizer;
        private File unixSocketDirectory;

        private ProcessBuilder.Redirect errRedirector = ProcessBuilder.Redirect.PIPE;
        private ProcessBuilder.Redirect outRedirector = ProcessBuilder.Redirect.PIPE;

        Builder() {
            config.put("timezone", "UTC");
            config.put("synchronous_commit", "off");
            config.put("max_connections", "300");
        }

        public Builder setPGStartupWait(Duration pgStartupWait) {
            Objects.requireNonNull(pgStartupWait);
            if (pgStartupWait.isNegative()) {
               throw new IllegalArgumentException("Negative durations are not permitted.");
            }

            this.pgStartupWait = pgStartupWait;
            return this;
        }
        public Builder setCleanDataDirectory(boolean cleanDataDirectory) {
            builderCleanDataDirectory = cleanDataDirectory;
            return this;
        }

        public Builder setRegisterShutdownHook(boolean registerShutdownHook) {
            builderRegisterShutdownHook = registerShutdownHook;
            return this;
        }

        public Builder setDataDirectory(Path path) {
            return setDataDirectory(path.toFile());
        }

        public Builder setDataDirectory(File directory) {
            builderDataDirectory = directory;
            return this;
        }

        public Builder setDataDirectory(String path) {
            return setDataDirectory(new File(path));
        }

        public Builder setServerConfig(String key, String value) {
            config.put(key, value);
            return this;
        }

        public Builder setLocaleConfig(String key, String value) {
            localeConfig.put(key, value);
            return this;
        }

        public Builder setConnectConfig(String key, String value) {
            connectConfig.put(key, value);
            return this;
        }

        public Builder setOverrideWorkingDirectory(File workingDirectory) {
            overrideWorkingDirectory = workingDirectory;
            return this;
        }

        public Builder setPort(int port) {
            builderPort = port;
            return this;
        }

        public Builder setErrorRedirector(ProcessBuilder.Redirect errRedirector) {
            this.errRedirector = errRedirector;
            return this;
        }

        public Builder setOutputRedirector(ProcessBuilder.Redirect outRedirector)
        {
            this.outRedirector = outRedirector;
            return this;
        }

        public Builder setPgBinaryResolver(PgBinaryResolver pgBinaryResolver) {
            this.pgBinaryResolver = pgBinaryResolver;
            return this;
        }

        public Builder setDataDirectoryCustomizer(final Consumer<File> dataDirectoryCustomizer) {
            this.dataDirectoryCustomizer = dataDirectoryCustomizer;
            return this;
        }

        /**
         * Makes the database accept connections only via a unix socket created in the given directory, TCP/IP is disabled.
         * Data sources and JDBC URLs provided by the library are configured accordingly.
         * The port only determines the name of the socket file, unless it is set, a random port whose socket
         * is not in use in the directory is chosen.
         * <p>
         * Requires the <a href="https://kohlschutter.github.io/junixsocket/">junixsocket</a> library on the classpath,
         * unless a different socket factory is set via the {@code socketFactory} connect config.
         * Not supported on Windows. The path of the socket file must not exceed 103 bytes on macOS and 107 bytes on Linux,
         * and the directory must not contain quotes or commas.
         */
        public Builder setUnixSocketDirectory(File directory) {
            unixSocketDirectory = directory;
            return this;
        }

        public Builder setUnixSocketDirectory(Path directory) {
            return setUnixSocketDirectory(directory.toFile());
        }

        public EmbeddedPostgres start() throws IOException {
            // The socket path, which contains the port, is configured before the server starts, so a unix socket
            // port is chosen here, and a failed start on it is not retried on another one
            final int port = builderPort == 0 && unixSocketDirectory != null ? detectUnixSocketPort(unixSocketDirectory) : builderPort;
            if (builderDataDirectory == null) {
                builderDataDirectory = Files.createTempDirectory("epg").toFile();
            }
            return new EmbeddedPostgres(parentDirectory, builderDataDirectory, builderCleanDataDirectory, builderRegisterShutdownHook,
                    config, localeConfig, port, connectConfig, pgBinaryResolver, errRedirector, outRedirector,
                    pgStartupWait, overrideWorkingDirectory, dataDirectoryCustomizer, this::nextPort, unixSocketDirectory);
        }

        int nextPort() throws IOException {
            return detectPort();
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) {
                return true;
            }
            if (o == null || getClass() != o.getClass()) {
                return false;
            }
            Builder builder = (Builder) o;
            return builderCleanDataDirectory == builder.builderCleanDataDirectory &&
                    builderRegisterShutdownHook == builder.builderRegisterShutdownHook &&
                    builderPort == builder.builderPort &&
                    Objects.equals(parentDirectory, builder.parentDirectory) &&
                    Objects.equals(builderDataDirectory, builder.builderDataDirectory) &&
                    Objects.equals(config, builder.config) &&
                    Objects.equals(localeConfig, builder.localeConfig) &&
                    Objects.equals(connectConfig, builder.connectConfig) &&
                    Objects.equals(pgBinaryResolver, builder.pgBinaryResolver) &&
                    Objects.equals(pgStartupWait, builder.pgStartupWait) &&
                    Objects.equals(errRedirector, builder.errRedirector) &&
                    Objects.equals(outRedirector, builder.outRedirector) &&
                    Objects.equals(unixSocketDirectory, builder.unixSocketDirectory) &&
                    Objects.equals(dataDirectoryCustomizer != null ? dataDirectoryCustomizer.getClass() : null,
                                   builder.dataDirectoryCustomizer != null ? builder.dataDirectoryCustomizer.getClass() : null);
        }

        @Override
        public int hashCode() {
            return Objects.hash(parentDirectory, builderDataDirectory, config, localeConfig, builderCleanDataDirectory, builderRegisterShutdownHook, builderPort, connectConfig, pgBinaryResolver, pgStartupWait, errRedirector, outRedirector, unixSocketDirectory);
        }
    }

    private void system(Command command, List<String> args)
    {
        try {
            final ProcessBuilder builder = new ProcessBuilder();

            command.applyTo(builder, args);
            builder.redirectErrorStream(true);
            builder.redirectError(errorRedirector);
            builder.redirectOutput(outputRedirector);

            final Process process = builder.start();

            if (outputRedirector.type() == ProcessBuilder.Redirect.Type.PIPE) {
                ProcessOutputLogger.logOutput(LOG, process, command.processName());
            }
            if (0 != process.waitFor()) {
                throw new IllegalStateException(String.format("Process %s failed", builder.command()));
            }
        } catch (final RuntimeException e) { // NOPMD
            throw e;
        } catch (final Exception e) {
            throw new RuntimeException(e);
        }
    }

    private static void mkdirs(File dir)
    {
        if (!dir.mkdirs() && !(dir.isDirectory() && dir.exists())) {
            throw new IllegalStateException("could not create " + dir);
        }
    }

    private static final Lock PREPARE_BINARIES_LOCK = new ReentrantLock();
    private static final Map<PgBinaryResolver, File> PREPARE_BINARIES = new HashMap<>();

    /**
     * Get current operating system string. The string is used in the appropriate postgres binary name.
     *
     * @return Current operating system string.
     */
    private static String getOS()
    {
        if (SystemUtils.IS_OS_WINDOWS) {
            return "Windows";
        }
        if (SystemUtils.IS_OS_MAC_OSX) {
            return "Darwin";
        }
        if (SystemUtils.IS_OS_LINUX) {
            return "Linux";
        }
        throw new UnsupportedOperationException("Unknown OS " + SystemUtils.OS_NAME);
    }

    /**
     * Get the machine architecture string. The string is used in the appropriate postgres binary name.
     *
     * @return Current machine architecture string.
     */
    private static String getArchitecture()
    {
        return "amd64".equals(SystemUtils.OS_ARCH) ? "x86_64" : SystemUtils.OS_ARCH;
    }

    /**
     * Unpack archive compressed by tar with xz compression. By default system tar is used (faster). If not found, then the
     * java implementation takes place.
     *
     * @param stream    A stream with the postgres binaries.
     * @param targetDir The directory to extract the content to.
     */
    private static void extractTxz(InputStream stream, File targetDir) throws IOException {
        try (
                XZInputStream xzIn = new XZInputStream(stream);
                TarArchiveInputStream tarIn = new TarArchiveInputStream(xzIn)
        ) {
            final Set<File> dirsToUpdate = new HashSet<>();
            final Phaser phaser = new Phaser(1);
            TarArchiveEntry entry;

            while ((entry = tarIn.getNextTarEntry()) != null) {
                final String individualFile = entry.getName();
                final File fsObject = new File(targetDir, individualFile);

                if (fsObject.exists()) {
                    fsObject.setLastModified(System.currentTimeMillis());

                    File parentDir = fsObject.getParentFile();
                    while (parentDir != null) {
                        dirsToUpdate.add(parentDir);
                        if (targetDir.equals(parentDir)) {
                            break;
                        }
                        parentDir = parentDir.getParentFile();
                    }
                } else if (entry.isSymbolicLink() || entry.isLink()) {
                    Path target = FileSystems.getDefault().getPath(entry.getLinkName());
                    Files.createSymbolicLink(fsObject.toPath(), target);
                } else if (entry.isFile()) {
                    byte[] content = new byte[(int) entry.getSize()];
                    int read = tarIn.read(content, 0, content.length);
                    if (read == -1) {
                        throw new IllegalStateException("could not read " + individualFile);
                    }
                    mkdirs(fsObject.getParentFile());

                    final AsynchronousFileChannel fileChannel = AsynchronousFileChannel.open(fsObject.toPath(), CREATE, WRITE);
                    final ByteBuffer buffer = ByteBuffer.wrap(content);

                    phaser.register();
                    fileChannel.write(buffer, 0, fileChannel, new CompletionHandler<Integer, Channel>() {
                        @Override
                        public void completed(Integer written, Channel channel) {
                            closeChannel(channel);
                        }

                        @Override
                        public void failed(Throwable error, Channel channel) {
                            LOG.error("Could not write file {}", fsObject.getAbsolutePath(), error);
                            closeChannel(channel);
                        }

                        private void closeChannel(Channel channel) {
                            try {
                                channel.close();
                            } catch (IOException e) {
                                LOG.error("Unexpected error while closing the channel", e);
                            } finally {
                                phaser.arriveAndDeregister();
                            }
                        }
                    });
                } else if (entry.isDirectory()) {
                    mkdirs(fsObject);
                } else {
                    throw new UnsupportedOperationException(
                            String.format("Unsupported entry found: %s", individualFile)
                    );
                }

                if (individualFile.startsWith("bin/") || individualFile.startsWith("./bin/")) {
                    fsObject.setExecutable(true, false);
                }
            }

            for (File updatedDir : dirsToUpdate) {
                updatedDir.setLastModified(System.currentTimeMillis());
            }

            phaser.arriveAndAwaitAdvance();
        }
    }

    private static File prepareBinaries(PgBinaryResolver pgBinaryResolver, File overrideWorkingDirectory)
    {
        PREPARE_BINARIES_LOCK.lock();
        try {
            if (PREPARE_BINARIES.containsKey(pgBinaryResolver) && PREPARE_BINARIES.get(pgBinaryResolver).exists()) {
                return PREPARE_BINARIES.get(pgBinaryResolver);
            }

            final String system = getOS();
            final String machineHardware = getArchitecture();

            LOG.info("Detected a {} {} system", system, machineHardware);
            File pgDir;
            final InputStream pgBinary;
            try {
                pgBinary = pgBinaryResolver.getPgBinary(system, machineHardware);
            } catch (final IOException e) {
                throw new ExceptionInInitializerError(e);
            }

            if (pgBinary == null) {
                throw new IllegalStateException("No Postgres binary found for " + system + " / " + machineHardware);
            }

            try (DigestInputStream pgArchiveData = new DigestInputStream(pgBinary, MessageDigest.getInstance("MD5"));
                 ByteArrayOutputStream baos = new ByteArrayOutputStream()) {
                IOUtils.copy(pgArchiveData, baos);
                pgArchiveData.close();

                String pgDigest = Hex.encodeHexString(pgArchiveData.getMessageDigest().digest());
                File workingDirectory = Optional.ofNullable(overrideWorkingDirectory).orElse(getWorkingDirectory());
                pgDir = new File(workingDirectory, String.format("PG-%s", pgDigest));

                mkdirs(pgDir);
                workingDirectory.setWritable(true, false);

                final File pgDirExists = new File(pgDir, ".exists");

                if (!isPgBinReady(pgDirExists)) {
                    File unpackLockFile = new File(pgDir, LOCK_FILE_NAME);
                    try (FileOutputStream lockStream = new FileOutputStream(unpackLockFile);
                         FileLock unpackLock = lockStream.getChannel().tryLock()) {
                        if (unpackLock != null) {
                            LOG.info("Extracting Postgres...");
                            try (ByteArrayInputStream bais = new ByteArrayInputStream(baos.toByteArray())) {
                                extractTxz(bais, pgDir);
                            }
                            if (!pgDirExists.createNewFile()) {
                                pgDirExists.setLastModified(System.currentTimeMillis());
                            }
                        } else {
                            // the other guy is unpacking for us.
                            int maxAttempts = 60;
                            while (!isPgBinReady(pgDirExists) && --maxAttempts > 0) {
                                Thread.sleep(1000L);
                            }
                            if (!isPgBinReady(pgDirExists)) {
                                throw new IllegalStateException("Waited 60 seconds for postgres to be unpacked but it never finished!");
                            }
                        }
                    } finally {
                        if (unpackLockFile.exists() && !unpackLockFile.delete()) {
                            LOG.error("could not remove lock file {}", unpackLockFile.getAbsolutePath());
                        }
                    }
                }
            } catch (final IOException | NoSuchAlgorithmException e) {
                LOG.error("Got error while unpacking Postgres", e);
                throw new ExceptionInInitializerError(e);
            } catch (final InterruptedException ie) {
                Thread.currentThread().interrupt();
                throw new ExceptionInInitializerError(ie);
            }
            PREPARE_BINARIES.put(pgBinaryResolver, pgDir);
            LOG.info("Postgres binaries at {}", pgDir);
            return pgDir;
        } finally {
            PREPARE_BINARIES_LOCK.unlock();
        }
    }

    private static boolean isPgBinReady(File pgDirExists) {
        if (!pgDirExists.exists()) {
            return false;
        }

        File parentDir = pgDirExists.getParentFile();
        File[] otherFiles = Optional.ofNullable(parentDir.listFiles(file -> !file.equals(pgDirExists))).orElseGet(() -> new File[0]);

        long contentLastModified = Stream.of(otherFiles).mapToLong(File::lastModified).max().orElse(Long.MAX_VALUE);
        return parentDir.lastModified() - 100 <= pgDirExists.lastModified() && contentLastModified <= pgDirExists.lastModified();
    }

    @Override
    public String toString()
    {
        return "EmbeddedPG-" + instanceId;
    }

    private final Command INIT_DB = new Command("initdb");
    private final Command POSTGRES = new Command("postgres");
    private final Command PG_CTL = new Command("pg_ctl");

    private class Command {

        private final String commandName;

        private Command(String commandName) {
            this.commandName = commandName;
        }

        public String processName() {
            return commandName;
        }

        public void applyTo(ProcessBuilder builder, List<String> arguments) {
            List<String> command = new ArrayList<>();

            if (LinuxUtils.isUnshareAvailable()) {
                command.addAll(Arrays.asList("unshare", "-U"));
            }

            String extension = SystemUtils.IS_OS_WINDOWS ? ".exe" : "";
            command.add(new File(pgDir, "bin/" + commandName + extension).getPath());
            command.addAll(arguments);

            builder.command(command);
        }
    }

    interface PortChooser {
        int choosePort() throws IOException;
    }

    /**
     * The server failed to start, or another server answers on its port: unlike a timeout, starting again on another
     * port can help.
     */
    private static final class StartFailedException extends IOException {
        StartFailedException(String message) {
            super(message);
        }
    }
}
