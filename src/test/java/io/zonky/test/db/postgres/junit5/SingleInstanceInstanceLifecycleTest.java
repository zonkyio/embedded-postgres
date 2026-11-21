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
import static io.zonky.test.db.postgres.junit5.SingleInstanceLifecycleSupport.showSetting;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.MethodOrderer.OrderAnnotation;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.junit.jupiter.api.extension.RegisterExtension;

@TestMethodOrder(OrderAnnotation.class)
public class SingleInstanceInstanceLifecycleTest
{
    private static final String WORK_MEM = "12MB";

    @RegisterExtension
    public SingleInstancePostgresExtension pg;

    // Customizing in the constructor is the case that broke when the instance was started in beforeAll only.
    public SingleInstanceInstanceLifecycleTest()
    {
        pg = EmbeddedPostgresExtension.singleInstance()
                .customize(builder -> builder.setServerConfig("work_mem", WORK_MEM));
    }

    @BeforeEach
    public void beforeEach() throws Exception
    {
        createTable(pg, "before_each");
    }

    @Test
    @Order(1)
    public void testInstanceIsAvailableInBeforeEach() throws Exception
    {
        assertTrue(existsTable(pg, "before_each"));
        assertEquals(WORK_MEM, showSetting(pg, "work_mem"));
        createTable(pg, "first_test");
    }

    @Test
    @Order(2)
    public void testEachTestGetsNewInstance() throws Exception
    {
        assertFalse(existsTable(pg, "first_test"));
    }
}
