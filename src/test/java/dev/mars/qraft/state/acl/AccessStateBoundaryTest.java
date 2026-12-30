/*
 * Copyright 2025 Mark Andrew Ray-Smith Cityline Ltd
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

package dev.mars.qraft.state.acl;

import dev.mars.qraft.raft.RaftCommandResult;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Checks rejected changes, login ownership and missing tables in older ACL snapshots.
 *
 * @author Mark Andrew Ray-Smith Cityline Ltd
 * @since 2026-12-30
 * @version 1.0
 */
class AccessStateBoundaryTest {
    private static final String FIRST = "11111111-1111-4111-8111-111111111111";
    private static final String SECOND = "22222222-2222-4222-8222-222222222222";

    @Test
    void missingJwtOptionsDoNotAddClaimsOrClockLeeway() {
        JwtConfig config = new JwtConfig(List.of("key"), null, null, null, null, null, null, null);
        assertEquals(new JwtConfig(List.of("key"), "", List.of(), Map.of(), Map.of(),
                Duration.ZERO, Duration.ZERO, Duration.ZERO), config);
        assertEquals("invalid_auth_method", AuthState.refusalOf(new AuthMethod(" ", "jwt", null, null,
                config, 0, 0)));
    }

    @Test
    void aRejectedUpdatePreservesTheMethodItsRulesAndTheirIndexes() {
        AuthState state = new AuthState();
        AuthMethod method = QraftStateStoreAuthTest.method("one");
        BindingRule rule = QraftStateStoreAuthTest.rule(FIRST, "one", "");
        assertEquals("auth_method_not_found", state.updateMethod(method, 1));
        assertEquals("binding_rule_not_found", state.updateRule(rule, 2));
        assertNull(state.createMethod(method, 3));
        assertNull(state.createRule(rule, 4));
        AuthState.Snapshot original = state.snapshot();
        assertEquals("binding_rule_exists", state.createRule(rule, 5));
        assertEquals("invalid_auth_method", state.updateMethod(
                new AuthMethod("one", "jwt", "", Duration.ofSeconds(59), method.config(), 0, 0), 6));
        assertEquals("invalid_binding_rule", state.updateRule(
                new BindingRule(FIRST, "", "one", "", BindType.SERVICE, "  ", 0, 0), 7));
        assertEquals(original, state.snapshot());
    }

    @Test
    void deletingOneMethodKeepsTheOtherLoginsAndRestoringAnEmptySnapshotClearsThem() {
        AuthState state = new AuthState();
        assertNull(state.createMethod(QraftStateStoreAuthTest.method("one"), 1));
        assertNull(state.createMethod(QraftStateStoreAuthTest.method("two"), 2));
        state.recordLogin(FIRST, "one");
        state.recordLogin(SECOND, "two");
        assertEquals(List.of(FIRST), state.deleteMethod("one"));
        assertEquals("two", state.loginMethodOf(SECOND).orElseThrow());
        assertTrue(state.method(null).isEmpty());
        assertTrue(state.rule(null).isEmpty());
        assertTrue(state.loginMethodOf(null).isEmpty());
        state.restore(new AuthState.Snapshot(null, null, null));
        assertEquals(new AuthState().snapshot(), state.snapshot());
    }

    @Test
    void roleEditsCannotStealNamesOrIntroduceDanglingPolicyLinks() {
        AclState state = new AclState();
        AclRole first = role(FIRST, "readers", List.of());
        assertInstanceOf(RaftCommandResult.NotFound.class, state.updateRole(first));
        assertInstanceOf(RaftCommandResult.NotFound.class, state.deleteRole(FIRST));
        assertInstanceOf(RaftCommandResult.NotFound.class, state.deletePolicy(FIRST));
        assertInstanceOf(RaftCommandResult.Success.class, state.createRole(first));
        assertInstanceOf(RaftCommandResult.Success.class, state.createRole(role(SECOND, "writers", List.of())));
        assertInstanceOf(RaftCommandResult.Success.class, state.updateRole(first));
        AclState.Snapshot before = state.snapshot();
        assertInstanceOf(RaftCommandResult.Refused.class, state.updateRole(role(FIRST, "writers", List.of())));
        assertInstanceOf(RaftCommandResult.Refused.class, state.updateRole(role(FIRST, "readers", List.of(SECOND))));
        assertEquals(before, state.snapshot());
        assertTrue(state.token("invalid").isEmpty());
        assertTrue(state.tokenBySecret(null).isEmpty());
        assertTrue(state.policy("invalid").isEmpty());
        assertTrue(state.role("invalid").isEmpty());
        assertTrue(state.policyByName(null).isEmpty());
        assertTrue(state.roleByName(null).isEmpty());
        assertEquals(new AclState.Snapshot(List.of(), List.of(), List.of(), 0),
                new AclState.Snapshot(null, null, null, 0));
    }

    private static AclRole role(String id, String name, List<String> policies) {
        return new AclRole(id, name, "", policies, List.of(), List.of());
    }
}
