/*
 * Copyright 2026 Mark Andrew Ray-Smith Cityline Ltd
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package dev.mars.qraft.server;

import dev.mars.qraft.server.http.HttpApiServer;
import dev.mars.qraft.state.QraftStateStore;

import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Observes real blocking queries under the condition's lock without adding test hooks to the service.
 *
 * @author Mark Andrew Ray-Smith Cityline Ltd
 * @since 2026-12-31
 * @version 1.0
 */
public final class IndexWaitHelper {
    private IndexWaitHelper() { }

    public static boolean waiting(QraftServerService service) {
        return waiting((QraftStateStore) field(HttpApiServer.class, service.httpApi().orElseThrow(), "stateStore"));
    }

    public static boolean waiting(QraftStateStore store) {
        ReentrantLock lock = (ReentrantLock) field(QraftStateStore.class, store, "indexLock");
        Condition condition = (Condition) field(QraftStateStore.class, store, "indexChanged");
        lock.lock();
        try {
            return lock.hasWaiters(condition);
        } finally {
            lock.unlock();
        }
    }

    private static Object field(Class<?> type, Object owner, String name) {
        try {
            var field = type.getDeclaredField(name);
            field.setAccessible(true);
            return field.get(owner);
        } catch (ReflectiveOperationException failure) {
            throw new AssertionError("Cannot observe the index wait", failure);
        }
    }
}
