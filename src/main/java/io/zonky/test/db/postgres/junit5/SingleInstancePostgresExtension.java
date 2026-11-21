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

import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import org.junit.jupiter.api.extension.AfterAllCallback;
import org.junit.jupiter.api.extension.AfterEachCallback;
import org.junit.jupiter.api.extension.BeforeAllCallback;
import org.junit.jupiter.api.extension.BeforeEachCallback;
import org.junit.jupiter.api.extension.ExtensionContext;

import java.io.IOException;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;

/**
 * Starts the embedded postgres before {@code @BeforeAll} methods when registered via a static field,
 * so a single instance is shared by all tests of the class, or before {@code @BeforeEach} methods when registered
 * via an instance field, so each test gets its own instance. With {@code @TestInstance(PER_CLASS)}, an instance field
 * also results in a single instance shared by all tests of the class.
 * <p>
 * Customizations must be applied before the instance starts, e.g. in the field initializer or the test constructor.
 */
public class SingleInstancePostgresExtension implements BeforeAllCallback, AfterAllCallback, BeforeEachCallback, AfterEachCallback {

    private volatile EmbeddedPostgres epg;
    // The unique id of the extension context that started the instance and is therefore responsible for closing it.
    // Callbacks of nested test classes and test methods only reuse an instance started by an enclosing context.
    private volatile String ownerContextId;
    private final List<Consumer<EmbeddedPostgres.Builder>> builderCustomizers = new CopyOnWriteArrayList<>();

    SingleInstancePostgresExtension() { }

    @Override
    public void beforeAll(ExtensionContext extensionContext) throws Exception {
        start(extensionContext);
    }

    @Override
    public void afterAll(ExtensionContext extensionContext) throws Exception {
        stop(extensionContext);
    }

    @Override
    public void beforeEach(ExtensionContext extensionContext) throws Exception {
        start(extensionContext);
    }

    @Override
    public void afterEach(ExtensionContext extensionContext) throws Exception {
        stop(extensionContext);
    }

    private void start(ExtensionContext extensionContext) throws IOException {
        if (epg != null) {
            return;
        }
        final EmbeddedPostgres.Builder builder = EmbeddedPostgres.builder();
        builderCustomizers.forEach(c -> c.accept(builder));
        epg = builder.start();
        ownerContextId = extensionContext.getUniqueId();
    }

    private void stop(ExtensionContext extensionContext) throws IOException {
        if (epg == null || !extensionContext.getUniqueId().equals(ownerContextId)) {
            return;
        }
        try {
            epg.close();
        } finally {
            epg = null;
            ownerContextId = null;
        }
    }

    public SingleInstancePostgresExtension customize(Consumer<EmbeddedPostgres.Builder> customizer) {
        if (epg != null) {
            throw new AssertionError("already started");
        }
        builderCustomizers.add(customizer);
        return this;
    }

    public EmbeddedPostgres getEmbeddedPostgres()
    {
        EmbeddedPostgres epg = this.epg;
        if (epg == null) {
            throw new AssertionError("JUnit test not started yet!");
        }
        return epg;
    }
}
