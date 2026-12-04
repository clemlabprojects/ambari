/**
 * Licensed to the Apache Software Foundation (ASF) under one
 * or more contributor license agreements.  See the NOTICE file
 * distributed with this work for additional information
 * regarding copyright ownership.  The ASF licenses this file
 * to you under the Apache License, Version 2.0 (the
 * "License"); you may not use this file except in compliance
 * with the License.  You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.apache.ambari.view.k8s.service;

import org.apache.ambari.view.k8s.model.ResolvedContext;

import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;

/**
 * Keeps, for a short time, what the pages of the view ask for again and again: a platform context as resolved for a
 * user. Resolving one reads the cluster through several calls to the Ambari REST API (a second or so for the managed
 * context), and the wizard, the Contexts page and the security page each ask on every visit.
 *
 * <p>Only the read endpoints use it. A deploy resolves its context itself, every time, so that it never acts on a
 * value that is seconds old. An entry belongs to one view instance, one user (the context is resolved with that
 * user's Ambari session, and may hold what only that user may read) and one cluster; saving or deleting a context
 * drops the instance's entries.
 */
public final class ResolvedContextCache {

    /** How long a resolved context, or the mark of a task done, is kept. */
    public static final long TTL_MILLIS = 30_000L;

    private record Key(String instance, String user, String contextId, String cluster) {}

    private record Entry(ResolvedContext context, long at) {}

    private static final Map<Key, Entry> CONTEXTS = new ConcurrentHashMap<>();
    private static final Map<String, Long> TASKS = new ConcurrentHashMap<>();
    private static volatile LongSupplier clock = System::currentTimeMillis;

    private ResolvedContextCache() {
    }

    /**
     * The context as resolved less than {@link #TTL_MILLIS} ago for the same instance, user and cluster, else as
     * {@code resolver} gives it now. A resolution that fails is not kept: the next call tries again.
     */
    public static ResolvedContext resolve(String instance, String user, String contextId, String cluster,
                                          Callable<ResolvedContext> resolver) throws Exception {
        Key key = new Key(text(instance), text(user), text(contextId), text(cluster));
        long now = clock.getAsLong();
        Entry kept = CONTEXTS.get(key);
        if (kept != null && now - kept.at() < TTL_MILLIS) {
            return kept.context();
        }
        ResolvedContext resolved = resolver.call();
        if (resolved != null) {
            CONTEXTS.put(key, new Entry(resolved, now));
        }
        return resolved;
    }

    /**
     * Whether a task that is worth running at most once per {@link #TTL_MILLIS} is due for the instance. The caller
     * runs it and then calls {@link #done}; a task that failed is not marked, so it is due again at once.
     */
    public static boolean due(String instance, String task) {
        Long at = TASKS.get(text(instance) + "/" + task);
        return at == null || clock.getAsLong() - at >= TTL_MILLIS;
    }

    /** Marks the task as just done for the instance, see {@link #due}. */
    public static void done(String instance, String task) {
        TASKS.put(text(instance) + "/" + task, clock.getAsLong());
    }

    /** Drops what is kept for the instance: its contexts changed. */
    public static void invalidate(String instance) {
        String name = text(instance);
        CONTEXTS.keySet().removeIf(key -> key.instance().equals(name));
        TASKS.keySet().removeIf(key -> key.startsWith(name + "/"));
    }

    /** For tests: the clock entries are dated with, and an empty cache. */
    static void reset(LongSupplier testClock) {
        clock = testClock == null ? System::currentTimeMillis : testClock;
        CONTEXTS.clear();
        TASKS.clear();
    }

    private static String text(String value) {
        return value == null ? "" : value;
    }
}
