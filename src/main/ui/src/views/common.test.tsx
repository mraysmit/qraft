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

import { fireEvent, render, renderHook, screen } from '@testing-library/react';
import { describe, expect, it } from 'vitest';
import type { Read } from '../api/client';
import {
  consistencyText, distinct, Failure, formatBytes, formatSince, healthCountsText, location, plural, scopeText,
  useLastSeen,
} from './common';

// The words every view shows a read's consistency, sizes, times and counts in (UI/UX design section 12), and the
// failure panel for a failure that is no answer from the server.

const meta = (changes: Partial<Omit<Read<unknown>, 'data'>> = {}): Omit<Read<unknown>, 'data'> => ({
  index: 12, requestId: 'req-1', answeredBy: 'server-1', consistency: 'default', knownLeader: true,
  lastContactMillis: 0, filtered: false, ...changes,
});

describe("a read's consistency in words", () => {
  it.each([
    [meta({ consistency: 'consistent' }), 'Consistent read: confirmed by the leader'],
    [meta(), "Default consistency: this server's applied state"],
    [meta({ knownLeader: false }), "Default consistency: this server's applied state, with no known leader"],
    [meta({ consistency: 'stale' }), "Stale read: this server's applied state"],
    [meta({ consistency: 'stale', lastContactMillis: 2500 }),
      "Stale read: this server's applied state, 2.5 s since it heard from the leader"],
    [meta({ consistency: 'stale', lastContactMillis: 120, knownLeader: false }),
      "Stale read: this server's applied state, 120 ms since it heard from the leader, with no known leader"],
    [meta({ consistency: null }), 'Consistency not reported'],
  ])('%#: %s', (read, said) => {
    expect(consistencyText(read)).toBe(said);
  });
});

describe('sizes, times and counts in words', () => {
  it('gives a size in bytes, kB or MB', () => {
    expect([0, 1023, 1024, 1536, 1024 * 1024, 5 * 1024 * 1024 + 512 * 1024].map(formatBytes))
      .toEqual(['0 B', '1023 B', '1.0 kB', '1.5 kB', '1.0 MB', '5.5 MB']);
  });

  it('gives how long ago in milliseconds, seconds or whole minutes', () => {
    expect([0, 999, 1000, 59_000, 60_000, 89_999, 90_000, 600_000].map(formatSince))
      .toEqual(['0 ms ago', '999 ms ago', '1.0 s ago', '59.0 s ago', '1 min ago', '1 min ago', '2 min ago', '10 min ago']);
  });

  it('gives a count with its noun, singular only for one', () => {
    expect([plural(0, 'service'), plural(1, 'service'), plural(2, 'service'), plural(2, 'policy', 'policies')])
      .toEqual(['0 services', '1 service', '2 services', '2 policies']);
  });

  it('gives counts by health, attention first, leaving out the states with none', () => {
    expect(healthCountsText({ passing: 2, critical: 1, warning: 0 })).toBe('1 critical, 2 passing');
    expect(healthCountsText({})).toBe('');
  });

  it('gives distinct values once each, or a dash for none, and where something runs', () => {
    expect(distinct(['dc1', 'dc2', 'dc1'])).toBe('dc1, dc2');
    expect(distinct([])).toBe('—');
    expect(location('dc1', null)).toBe('dc1 / no region');
    expect(location(null, 'eu-west')).toBe('no datacenter / eu-west');
  });

  it('names the default scope in words and any other by its tenant and namespace', () => {
    expect(scopeText({ tenant: 'default', namespace: 'default' })).toBe('the default tenant and namespace');
    expect(scopeText({ tenant: 'acme', namespace: 'default' })).toBe('tenant acme, namespace default');
  });
});

describe('what a page last showed of a thing', () => {
  it('is the thing while it is read, as it was once it goes, and nothing for a page of another name', () => {
    const { result, rerender } = renderHook(({ name, value }: { name: string; value: number | undefined }) =>
      useLastSeen(name, value), { initialProps: { name: 'acme', value: undefined as number | undefined } });
    expect(result.current).toBeUndefined();

    rerender({ name: 'acme', value: 1 });
    expect(result.current).toBe(1);
    rerender({ name: 'acme', value: 2 });
    expect(result.current).toBe(2);
    rerender({ name: 'acme', value: undefined });
    expect(result.current).toBe(2);
    rerender({ name: 'other', value: undefined });
    expect(result.current).toBeUndefined();
  });
});

describe('the failure panel', () => {
  it('gives a failure that is no error by what it is, and reads again when asked', () => {
    let again = 0;
    render(<Failure title="The keys could not be read" error="the tab went offline" onRetry={() => (again += 1)} />);

    const panel = screen.getByLabelText('The keys could not be read');
    expect(panel).toHaveTextContent('the tab went offline');
    fireEvent.click(screen.getByText('Read again'));
    expect(again).toBe(1);
  });
});
