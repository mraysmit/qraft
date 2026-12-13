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
import { createApi, MalformedResponseError } from './client';
import type { QraftEvent } from './schemas';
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

/**
 * The saved event streams, the text the server sent, each a JSON string (Vite imports no raw text from outside the
 * interface's folder): each read here by the interface's own watch.
 */
const STREAMS = Object.entries(import.meta.glob<string>('../../../../../target/ui-contract/streams/*.json',
  { eager: true, import: 'default' }))
  .map(([path, text]) => ({ file: path.slice(path.lastIndexOf('/') + 1), text }));

/** What the interface's watch makes of a saved stream: its events, and the error that ends it. */
function watched(text: string): Promise<{ events: QraftEvent[]; ended: unknown }> {
  const fetcher = (() => Promise.resolve(new Response(text, { status: 200,
    headers: { 'Content-Type': 'text/event-stream' } }))) as typeof fetch;
  const events: QraftEvent[] = [];
  return new Promise((resolve) => {
    createApi('/', fetcher).watchEvents({}, {
      onEvent: (event) => events.push(event),
      onEnd: (end) => resolve({ events, ended: end }),
      onError: (error) => resolve({ events, ended: error }),
    });
  });
}

/** Maven runs Vitest in this mode, after the Java tests have saved the answers (pom.xml, the vitest execution). */
const IN_BUILD = import.meta.env.MODE === 'maven';

const answerOf = (file: string) => file.slice(0, file.includes('--') ? file.indexOf('--') : file.lastIndexOf('.'));

describe.skipIf(!IN_BUILD && STREAMS.length === 0)('the event stream a real server sent', () => {
  it('is saved', () => {
    expect(STREAMS.map(({ file }) => file),
      'AdminUiDataContractTest saved no event stream below target/ui-contract/streams/')
      .not.toEqual([]);
  });

  it.each(STREAMS)('$file is read by the interface as events, until the saved stream stops', async ({ text }) => {
    const { events, ended } = await watched(text);

    expect(events.length).toBeGreaterThan(0);
    expect(ended).not.toBeInstanceOf(MalformedResponseError);
    // A saved stream stops where the server's went on: the watch says it closed without its end.
    expect(ended).toMatchObject({ code: 'watch_closed' });
  });
});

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
