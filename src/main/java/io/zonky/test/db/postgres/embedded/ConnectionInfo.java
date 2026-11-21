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

import java.io.UnsupportedEncodingException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;

import static java.util.Collections.emptyMap;
import static java.util.Collections.unmodifiableMap;

public class ConnectionInfo {

    private static final String JDBC_FORMAT = "jdbc:postgresql://localhost:%d/%s?user=%s";

    private final String dbName;
    private final int port;
    private final String user;
    private final Map<String, String> properties;

    public ConnectionInfo(final String dbName, final int port, final String user) {
        this(dbName, port, user, emptyMap());
    }

    public ConnectionInfo(final String dbName, final int port, final String user, final Map<String, String> properties) {
        this.dbName = dbName;
        this.port = port;
        this.user = user;
        this.properties = new HashMap<>(properties);
    }

    public String getUser() {
        return user;
    }

    public String getDbName() {
        return dbName;
    }

    public int getPort() {
        return port;
    }

    public Map<String, String> getProperties() {
        return unmodifiableMap(properties);
    }

    /**
     * Returns the JDBC connection string of the database, including the user and all connection properties.
     */
    public String getJdbcUrl() {
        StringBuilder url = new StringBuilder(String.format(JDBC_FORMAT, port, dbName, user));
        properties.forEach((key, value) -> url.append('&').append(key).append('=').append(urlEncode(value)));
        return url.toString();
    }

    private static String urlEncode(String value) {
        try {
            return URLEncoder.encode(value, StandardCharsets.UTF_8.name());
        } catch (UnsupportedEncodingException e) {
            throw new IllegalStateException(e);
        }
    }
}
