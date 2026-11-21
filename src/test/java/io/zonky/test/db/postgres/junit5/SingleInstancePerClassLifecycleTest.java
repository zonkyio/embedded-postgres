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

import static io.zonky.test.db.postgres.junit5.SingleInstanceLifecycleSupport.createTable;
import static io.zonky.test.db.postgres.junit5.SingleInstanceLifecycleSupport.existsTable;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.MethodOrderer.OrderAnnotation;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.TestInstance.Lifecycle;
import org.junit.jupiter.api.TestMethodOrder;
import org.junit.jupiter.api.extension.RegisterExtension;

@TestInstance(Lifecycle.PER_CLASS)
@TestMethodOrder(OrderAnnotation.class)
public class SingleInstancePerClassLifecycleTest
{
    @RegisterExtension
    public SingleInstancePostgresExtension pg = EmbeddedPostgresExtension.singleInstance();

    @BeforeEach
    public void beforeEach() throws Exception
    {
        assertTrue(pg.getEmbeddedPostgres().getPort() > 0);
    }

    @Test
    @Order(1)
    public void testCreateTable() throws Exception
    {
        createTable(pg, "first_test");
        assertTrue(existsTable(pg, "first_test"));
    }

    @Test
    @Order(2)
    public void testInstanceIsAvailable() throws Exception
    {
        assertTrue(pg.getEmbeddedPostgres().getPort() > 0);
    }
}
