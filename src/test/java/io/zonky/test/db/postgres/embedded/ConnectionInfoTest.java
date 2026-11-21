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

import java.util.LinkedHashMap;
import java.util.Map;

import org.junit.jupiter.api.Test;

public class ConnectionInfoTest
{
    @Test
    public void testJdbcUrl()
    {
        ConnectionInfo connectionInfo = new ConnectionInfo("testdb", 5432, "postgres");
        assertEquals("jdbc:postgresql://localhost:5432/testdb?user=postgres", connectionInfo.getJdbcUrl());
    }

    @Test
    public void testJdbcUrlWithProperties()
    {
        Map<String, String> properties = new LinkedHashMap<>();
        properties.put("connectTimeout", "20");
        ConnectionInfo connectionInfo = new ConnectionInfo("testdb", 5432, "postgres", properties);
        assertEquals("jdbc:postgresql://localhost:5432/testdb?user=postgres&connectTimeout=20", connectionInfo.getJdbcUrl());
    }

    @Test
    public void testJdbcUrlWithSpecialCharacters()
    {
        Map<String, String> properties = new LinkedHashMap<>();
        properties.put("options", "-c search_path=a&b");
        ConnectionInfo connectionInfo = new ConnectionInfo("testdb", 5432, "postgres", properties);
        assertEquals("jdbc:postgresql://localhost:5432/testdb?user=postgres&options=-c+search_path%3Da%26b", connectionInfo.getJdbcUrl());
    }
}
