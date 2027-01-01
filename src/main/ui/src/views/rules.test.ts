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

import { describe, expect, it } from 'vitest';
import { EXPLANATION } from '../api/fixtures';
import { ExplanationSchema } from '../api/schemas';
import { explanationText, rulesOf } from './rules';

describe('scope and identity in access decisions', () => {
  it('distinguishes prefix scopes from exact names even when the resource and name coincide', () => {
    const rows = rulesOf({
      tenant_prefix: { ac: { namespace_prefix: { prod: { key_prefix: { 'app/': { policy: 'deny' } } } } } },
      tenant: { ac: { namespace: { prod: { key_prefix: { 'app/': { policy: 'read' } } } } } },
    });
    expect(rows).toEqual([
      { resource: 'key', match: 'prefix', name: 'app/', access: 'deny', tenant: 'ac*', namespace: 'prod*' },
      { resource: 'key', match: 'prefix', name: 'app/', access: 'read', tenant: 'ac', namespace: 'prod' },
    ]);
  });

  it('never invents grants from empty or malformed scope blocks', () => {
    expect(rulesOf({ tenant: null, namespace: [], service: 'write', key: false })).toEqual([]);
  });

  it('keeps the policy and role IDs when their display names are unavailable', () => {
    const explanation = ExplanationSchema.parse({ ...EXPLANATION,
      policy: { id: 'policy-1', name: null }, role: { id: 'role-2', name: null } });
    expect(explanationText(explanation)).toContain('of policy policy-1 through role role-2');
    expect(explanationText({ ...explanation, role: { id: 'role-2', name: 'operations' } }))
      .toContain('through role operations');
  });

  it('distinguishes a node identity from a policy granting the same right', () => {
    const explanation = ExplanationSchema.parse({ ...EXPLANATION, policy: undefined,
      rule: { resource: 'node', name: 'web-1', prefix: false, access: 'write' },
      nodeIdentity: { nodeName: 'web-1' } });
    expect(explanationText(explanation)).toContain('node web-1: write of the node identity web-1');
  });
});
