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
import { z, type ZodType } from 'zod';
import {
  AclStatusSchema, AuditSchema, AuthorizationSchema, CatalogNodeSchema, CheckEntrySchema, ConfigurationSchema,
  ConsulSessionSchema, DeregistrationSchema, ErrorEnvelopeSchema, EventPageSchema, ExplanationSchema,
  HealthEntrySchema, KvEntrySchema, LocksSchema, MembersSchema, NamespaceSchema, PolicySchema, RaftStatusSchema,
  ReadySchema, RegistrationSchema, ScopesSchema, ServiceNamesSchema, ServiceSummarySchema, SessionsSchema,
  StorageSchema, TenantSchema, TokenSchema,
} from './schemas';

// Interface contract task list, decision 1: the answers AdminUiDataContractTest read from a real server, saved below
// target/ui-contract/ as <answer>--<case>.json, each parsed here with the schema client.ts parses that answer with.
// The schemas are the one definition of what the interface reads; the Java test no longer keeps a copy of them.

/** Each answer the interface reads, by the name the Java test saves it under, with the schema client.ts reads it by. */
const ANSWERS: Record<string, ZodType> = {
  'raft-status': RaftStatusSchema,
  ready: ReadySchema,
  error: ErrorEnvelopeSchema,
  'catalog-services': ServiceNamesSchema,
  'catalog-nodes': z.array(CatalogNodeSchema),
  'health-service': z.array(HealthEntrySchema),
  'health-state': z.array(CheckEntrySchema),
  'services-summary': z.array(ServiceSummarySchema),
  tenants: z.array(TenantSchema),
  tenant: TenantSchema,
  namespaces: z.array(NamespaceSchema),
  namespace: NamespaceSchema,
  members: MembersSchema,
  storage: StorageSchema,
  events: EventPageSchema,
  configuration: ConfigurationSchema,
  token: TokenSchema,
  tokens: z.array(TokenSchema),
  authorizations: z.array(AuthorizationSchema),
  policy: PolicySchema,
  policies: z.array(PolicySchema),
  explanation: ExplanationSchema,
  'acl-status': AclStatusSchema,
  registration: RegistrationSchema,
  deregistration: DeregistrationSchema,
  'kv-keys': z.array(z.string()),
  'kv-entries': z.array(KvEntrySchema),
  'write-outcome': z.boolean(),
  sessions: SessionsSchema,
  'renewed-session': z.array(ConsulSessionSchema),
  locks: LocksSchema,
  scopes: ScopesSchema,
  audit: AuditSchema,
};

/** The saved answers, by file name. Read when the test is transformed, so a build writes them before Vitest starts. */
const SAVED = Object.entries(import.meta.glob<unknown>('../../../../../target/ui-contract/*.json',
  { eager: true, import: 'default' }))
  .map(([path, answer]) => ({ file: path.slice(path.lastIndexOf('/') + 1), answer }));

/** Maven runs Vitest in this mode, after the Java tests have saved the answers (pom.xml, the vitest execution). */
const IN_BUILD = import.meta.env.MODE === 'maven';

const answerOf = (file: string) => file.slice(0, file.includes('--') ? file.indexOf('--') : file.lastIndexOf('.'));

describe.skipIf(!IN_BUILD && SAVED.length === 0)('the answers a real server gave', () => {
  it('include an answer of each kind the interface reads', () => {
    const answered = new Set(SAVED.map(({ file }) => answerOf(file)));

    expect(Object.keys(ANSWERS).filter((answer) => !answered.has(answer)),
      'AdminUiDataContractTest saved no such answer below target/ui-contract/').toEqual([]);
  });

  it('are each an answer the interface reads', () => {
    expect(SAVED.map(({ file }) => file).filter((file) => ANSWERS[answerOf(file)] === undefined),
      'saved answers no schema here is named for').toEqual([]);
  });

  it('are each read by the interface without a fault', () => {
    const faults = SAVED.flatMap(({ file, answer }) => {
      const schema = ANSWERS[answerOf(file)];
      if (schema === undefined) return [];
      const parsed = schema.safeParse(answer);
      return parsed.success ? [] : [`${file}: ${z.prettifyError(parsed.error)}`];
    });

    expect(faults).toEqual([]);
  });
});
