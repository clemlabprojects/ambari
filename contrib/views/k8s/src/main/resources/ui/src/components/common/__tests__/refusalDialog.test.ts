/*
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
import { act, screen, waitFor } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { refusalText, showRefusal } from '../refusalDialog';

const HTTPS = "'Enable internal HTTPS' (Chart Settings step) is off, and Trino needs it to read the directory for"
  + " groups of the security profile 'ipa'. Turn it on (Upgrade / Config for a running release), or empty that"
  + " profile's directory for groups (Global Security page).";

describe('refusals of a redeploy and of the Deploy click (review 20, R13-3)', () => {
  it('gives the server\'s sentence without the status the deploy call puts first', () => {
    expect(refusalText(new Error(`Submit failed: 400: ${HTTPS}`), 'x')).toBe(HTTPS);
    expect(refusalText(new Error('Submit failed: 500'), 'Failed to resync release')).toBe('Failed to resync release');
    expect(refusalText('A refusal of the platform grants preview.', 'x')).toBe('A refusal of the platform grants preview.');
    expect(refusalText(new Error('HTTP 400 – {"error":"Refused: a {0} filter."}'), 'x')).toBe('Refused: a {0} filter.');
  });

  it('shows it in a dialog that stays until the operator closes it', async () => {
    jest.useFakeTimers();
    act(() => {
      showRefusal('Resync of trino not started', new Error(`Submit failed: 400: ${HTTPS}`), 'Failed to resync release');
    });
    // A toast would be gone long before this.
    act(() => { jest.advanceTimersByTime(60_000); });
    jest.useRealTimers();

    expect(await screen.findByText('Resync of trino not started')).toBeTruthy();
    expect(screen.getByText(HTTPS)).toBeTruthy();
    await userEvent.click(screen.getByRole('button', { name: 'OK' }));
    await waitFor(() => expect(screen.queryByText(HTTPS)).toBeNull());
  });
});
