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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.apache.ambari.view.k8s.model.ResolvedContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Resolving a platform context reads the cluster through several Ambari REST calls. The pages ask for the same
 * context again and again, so the read endpoints keep the answer briefly, per user, and never a failure.
 */
class ResolvedContextCacheTest {

    private final AtomicLong now = new AtomicLong(1_000_000L);
    private final AtomicInteger resolutions = new AtomicInteger();

    @BeforeEach
    void setUp() {
        ResolvedContextCache.reset(now::get);
    }

    @AfterEach
    void tearDown() {
        ResolvedContextCache.reset(null);
    }

    private ResolvedContext resolve(String instance, String user, String context) throws Exception {
        return ResolvedContextCache.resolve(instance, user, context, "c1", () -> {
            resolutions.incrementAndGet();
            ResolvedContext rc = new ResolvedContext();
            rc.setId(context);
            return rc;
        });
    }

    @Test
    void aSecondReadWithinThePeriodDoesNotResolveAgain() throws Exception {
        ResolvedContext first = resolve("kdps", "ops", "default");
        now.addAndGet(ResolvedContextCache.TTL_MILLIS - 1);

        assertSame(first, resolve("kdps", "ops", "default"));
        assertEquals(1, resolutions.get());
    }

    @Test
    void afterThePeriodTheContextIsResolvedAgain() throws Exception {
        ResolvedContext first = resolve("kdps", "ops", "default");
        now.addAndGet(ResolvedContextCache.TTL_MILLIS);

        assertNotSame(first, resolve("kdps", "ops", "default"));
        assertEquals(2, resolutions.get());
    }

    @Test
    void anotherUserContextOrInstanceIsResolvedForItself() throws Exception {
        // A context is resolved with the caller's Ambari session: what one user may read is not handed to another.
        resolve("kdps", "ops", "default");
        resolve("kdps", "alice", "default");
        resolve("kdps", "ops", "cdp-prod");
        resolve("other", "ops", "default");

        assertEquals(4, resolutions.get());
    }

    @Test
    void aFailedResolutionIsNotKept() throws Exception {
        assertThrows(IllegalStateException.class, () -> ResolvedContextCache.resolve("kdps", "ops", "default", "c1",
                () -> { throw new IllegalStateException("Ambari unreachable"); }));

        resolve("kdps", "ops", "default");
        assertEquals(1, resolutions.get(), "the next call resolves for real");
    }

    @Test
    void savingOrDeletingAContextDropsWhatTheInstanceKept() throws Exception {
        resolve("kdps", "ops", "default");
        resolve("other", "ops", "default");
        ResolvedContextCache.done("kdps", "task");

        ResolvedContextCache.invalidate("kdps");

        resolve("kdps", "ops", "default");
        resolve("other", "ops", "default");
        assertEquals(3, resolutions.get(), "the other instance keeps its own");
        assertTrue(ResolvedContextCache.due("kdps", "task"));
    }

    @Test
    void aTaskIsDueOncePerPeriodAndAgainAtOnceWhenItWasNotMarkedDone() {
        assertTrue(ResolvedContextCache.due("kdps", "reconcile"));
        // It failed: not marked, so still due.
        assertTrue(ResolvedContextCache.due("kdps", "reconcile"));

        ResolvedContextCache.done("kdps", "reconcile");
        assertFalse(ResolvedContextCache.due("kdps", "reconcile"));
        assertTrue(ResolvedContextCache.due("other", "reconcile"));

        now.addAndGet(ResolvedContextCache.TTL_MILLIS);
        assertTrue(ResolvedContextCache.due("kdps", "reconcile"));
    }
}
