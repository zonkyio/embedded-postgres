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
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.MethodOrderer.OrderAnnotation;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.junit.jupiter.api.extension.RegisterExtension;

@TestMethodOrder(OrderAnnotation.class)
public class SingleInstanceStaticLifecycleTest
{
    @RegisterExtension
    public static SingleInstancePostgresExtension pg = EmbeddedPostgresExtension.singleInstance();

    private static EmbeddedPostgres classInstance;

    @BeforeAll
    public static void beforeAll() throws Exception
    {
        classInstance = pg.getEmbeddedPostgres();
        createTable(pg, "before_all");
    }

    @BeforeEach
    public void beforeEach()
    {
        assertSame(classInstance, pg.getEmbeddedPostgres());
    }

    @Test
    @Order(1)
    public void testInstanceIsAvailableInBeforeAll() throws Exception
    {
        assertTrue(existsTable(pg, "before_all"));
        createTable(pg, "first_test");
    }

    @Test
    @Order(2)
    public void testInstanceIsSharedByAllTests() throws Exception
    {
        assertTrue(existsTable(pg, "first_test"));
    }

    // Two nested classes, so that closing the instance after the first one would fail the second one.
    @Nested
    public class FirstNestedTests
    {
        @Test
        public void testNestedClassReusesInstance() throws Exception
        {
            assertSame(classInstance, pg.getEmbeddedPostgres());
            assertTrue(existsTable(pg, "before_all"));
        }
    }

    @Nested
    public class SecondNestedTests
    {
        @Test
        public void testNestedClassReusesInstance() throws Exception
        {
            assertSame(classInstance, pg.getEmbeddedPostgres());
            assertTrue(existsTable(pg, "before_all"));
        }
    }
}
