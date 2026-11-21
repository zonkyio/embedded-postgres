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
package io.zonky.test.db.postgres.junit5;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;

final class SingleInstanceLifecycleSupport
{
    private SingleInstanceLifecycleSupport() {}

    static void createTable(SingleInstancePostgresExtension extension, String table) throws SQLException
    {
        try (Connection connection = extension.getEmbeddedPostgres().getPostgresDatabase().getConnection();
             Statement statement = connection.createStatement()) {
            statement.execute(String.format("CREATE TABLE public.%s (a INTEGER)", table));
        }
    }

    static boolean existsTable(SingleInstancePostgresExtension extension, String table) throws SQLException
    {
        try (Connection connection = extension.getEmbeddedPostgres().getPostgresDatabase().getConnection();
             Statement statement = connection.createStatement()) {
            String query = String.format("SELECT EXISTS (SELECT FROM information_schema.tables WHERE table_schema = 'public' AND table_name = '%s')", table);
            ResultSet resultSet = statement.executeQuery(query);
            resultSet.next();
            return resultSet.getBoolean(1);
        }
    }

    static String showSetting(SingleInstancePostgresExtension extension, String setting) throws SQLException
    {
        try (Connection connection = extension.getEmbeddedPostgres().getPostgresDatabase().getConnection();
             Statement statement = connection.createStatement()) {
            ResultSet resultSet = statement.executeQuery("SHOW " + setting);
            resultSet.next();
            return resultSet.getString(1);
        }
    }
}
