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
import { render, screen, waitFor } from '@testing-library/react';
import { fieldsInErrorLine, focusFirstFieldInError, shortReason } from '../fieldsInError';
import InstallStep from '../../components/wizard/InstallStep';

jest.mock('../../api/client', () => ({
  getClusterCapabilities: jest.fn(() => Promise.resolve({ platform: 'kubernetes' })),
  listGitOpsProfiles: jest.fn(() => Promise.resolve({ canConfigure: false, items: [] })),
}));
// The installation modal pulls in the service icons, which jest does not load; its auth cascade changes nothing here.
jest.mock('../../components/ServiceInstallationModal', () => ({
  resolveAuthCascade: jest.fn(() => undefined),
  applyAuthCascadeToFields: jest.fn((fields: any) => fields),
}));

describe('the line naming the fields in error', () => {
  it('keeps the reason to a few words', () => {
    expect(shortReason('Must contain {0}, the user name, e.g. (uid={0}): without it Trino could give a person'
      + ' someone else\'s groups.')).toBe('must contain {0}');
    expect(shortReason('Required: a half-filled directory gives nobody groups.')).toBe('required');
    expect(shortReason('Give an ldap:// or ldaps:// address: Trino\'s group provider reads no other.'))
      .toBe('give an ldap:// or ldaps:// address');
    expect(shortReason('It holds ${name:key}, which Trino replaces')).toBe('it holds ${name:key}');
    expect(shortReason('Required')).toBe('required');
  });

  it('names one field, several, and the first three of many', () => {
    expect(fieldsInErrorLine([])).toBeUndefined();
    expect(fieldsInErrorLine([{ label: 'User Search Filter', reason: 'Must contain {0}, the user name' }]))
      .toBe('User Search Filter: must contain {0}');
    const many = ['Directory URL', 'Bind DN', 'User Base DN', 'User Search Filter', 'Override 1']
      .map((label) => ({ label, reason: 'Required: a half-filled directory gives nobody groups.' }));
    expect(fieldsInErrorLine(many.slice(0, 2))).toBe('Directory URL: required; Bind DN: required');
    expect(fieldsInErrorLine(many))
      .toBe('Directory URL: required; Bind DN: required; User Base DN: required; and 2 more');
  });
});

describe('Next on a wizard step with a field in error', () => {
  const scrolled = jest.fn();
  beforeAll(() => { (Element.prototype as any).scrollIntoView = scrolled; });
  beforeEach(() => scrolled.mockClear());

  // The Chart Settings form as the wizard gives it once Next was clicked there: the option its checks refuse carries
  // the error (withFieldErrors), below a field that is fine.
  const chartStep = (error?: string) => (
    <div data-testid="step">
      <InstallStep
        definition={{ form: [
          { name: 'server.workers', label: 'Workers', type: 'number' },
          { name: 'hive.write', label: 'Allow Trino to create tables in Hive', type: 'boolean', ...(error ? { error } : {}) },
        ] }}
        data={{ server: { workers: 2 }, hive: { write: true } }}
        onChange={() => undefined}
        mode="chart"
      />
    </div>
  );

  it('brings the option in error into view and puts the focus in it, once the step draws it red', async () => {
    const { rerender } = render(chartStep());
    // Next is clicked: the check fails, and the step is drawn again with the option red.
    focusFirstFieldInError(screen.getByTestId('step'));
    rerender(chartStep('Trino could not create tables in Hive.'));

    const option = screen.getByRole('checkbox', { name: /Allow Trino to create tables in Hive/ });
    await waitFor(() => expect(option).toHaveFocus());
    expect(scrolled).toHaveBeenCalledWith({ block: 'center', behavior: 'smooth' });
  });

  it('moves nothing when no field of the step is red', async () => {
    render(chartStep());
    const before = document.activeElement;
    focusFirstFieldInError(screen.getByTestId('step'), 2);
    await new Promise((r) => setTimeout(r, 120));
    expect(document.activeElement).toBe(before);
    expect(scrolled).not.toHaveBeenCalled();
  });
});
