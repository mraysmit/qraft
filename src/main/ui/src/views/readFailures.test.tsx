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

import { fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import { describe, expect, it } from 'vitest';
import { App } from '../App';
import { unrestricted } from '../access';
import { ApiError, type QraftApi } from '../api/client';
import { POLICY, TOKEN } from '../api/fixtures';
import { BOOTSTRAP, fakeApi, manualScheduler, SESSION_A } from './testing';

// UI test coverage task list, step 4: every page that reads something says, in its own words, that the read failed,
// with the server's code and request ID, and reads again when asked. Services, Health Checks and the status strip have
// tests of their own in views.test.tsx.

type Read = keyof QraftApi;

/** An API whose `failing` read is refused until `recover` is called; `calls` counts that read's requests. */
function failingOnce(failing: Read) {
  const working = fakeApi();
  let refused = true;
  const counter = { calls: 0 };
  const api: QraftApi = {
    ...working,
    [failing]: (...args: unknown[]) => {
      counter.calls += 1;
      if (refused) {
        return Promise.reject(new ApiError(`/${failing}`, 503, 'leader_unavailable', 'No leader is known', true,
          'req-60', null));
      }
      return (working[failing] as (...given: unknown[]) => unknown)(...args);
    },
  };
  return { api, counter, recover: () => (refused = false) };
}

const PAGES: [string, string, Read, string][] = [
  ['the key/value folder', '/ui/kv', 'kvLevel', 'The keys could not be read'],
  ['a key', '/ui/kv?path=app%2Fconfig', 'kvEntry', 'The key could not be read'],
  ['Locks', '/ui/locks', 'locks', 'The locks could not be read'],
  ['Raft Members', '/ui/members', 'members', 'Raft members could not be read'],
  ['Nodes and Clients', '/ui/nodes', 'nodes', 'Nodes could not be read'],
  ["Nodes and Clients' servers", '/ui/nodes', 'members', 'Servers could not be read'],
  ['Storage & Snapshots', '/ui/storage', 'storage', 'Storage could not be read'],
  ['Access', '/ui/access', 'aclStatus', 'The security status could not be read'],
  ['Tokens', '/ui/access/tokens', 'tokens', 'Tokens could not be read'],
  ['a token', `/ui/access/tokens/${TOKEN.accessorId}`, 'token', 'The token could not be read'],
  ['Policies', '/ui/access/policies', 'policies', 'Policies could not be read'],
  ['a policy', `/ui/access/policies/${POLICY.id}`, 'policy', 'The policy could not be read'],
  ['Sessions', '/ui/sessions', 'sessions', 'The sessions could not be read'],
  ['a session', `/ui/sessions/${SESSION_A}`, 'sessions', 'The session could not be read'],
  ["a session's held keys", `/ui/sessions/${SESSION_A}`, 'locks', 'The keys it holds could not be read'],
  ['Tenants', '/ui/tenants', 'scopes', 'The tenants could not be read'],
  ["a namespace's services", '/ui/namespaces/acme/prod', 'servicesSummary', 'Its services could not be read'],
  ["a namespace's held keys", '/ui/namespaces/acme/prod', 'locks', 'Its held keys could not be read'],
  ['a service', '/ui/services/web', 'serviceHealth', 'Service web could not be read'],
];

describe('a page whose read failed', () => {
  it.each(PAGES)('%s says so, with the code and request ID, and reads again when asked', async (_, address, failing, title) => {
    window.history.pushState(null, '', address);
    const { api, counter, recover } = failingOnce(failing);
    render(<App bootstrap={BOOTSTRAP} api={api} scheduler={manualScheduler().scheduler} access={unrestricted('token')} />);

    const failure = await screen.findByLabelText(title);
    expect(failure).toHaveAttribute('role', 'alert');
    expect(failure).toHaveTextContent('Code: leader_unavailable');
    expect(failure).toHaveTextContent('Request ID: req-60');
    const refused = counter.calls;

    recover();
    fireEvent.click(within(failure).getByText('Read again'));

    await waitFor(() => expect(screen.queryByLabelText(title)).toBeNull());
    expect(counter.calls).toBeGreaterThan(refused);
  });
});

describe('the scope selector', () => {
  it.each([
    ['tenants', 'tenants'],
    ['namespaces', 'namespaces'],
  ] as const)('says when the %s cannot be listed', async (_, failing) => {
    window.history.pushState(null, '', '/ui/services');
    const { api } = failingOnce(failing);
    render(<App bootstrap={BOOTSTRAP} api={api} scheduler={manualScheduler().scheduler} access={unrestricted('token')} />);

    expect(await screen.findByText('The scopes could not be listed: No leader is known')).toBeInTheDocument();
  });
});
