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
import React from 'react';
import { render, screen, waitFor, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import {
  askOutdatedServiceRestarts, declinedServices, DIALOG_WIDTH, NARROW_QUERY, OutdatedServicesChoice, RESTART_TITLE,
  type OutdatedService,
} from '../outdatedServices';

/** The proxy hosts as a real cluster has them: a comma-separated list without spaces, 7 before and 6 after. */
const BEFORE = '10.244.0.0/16,192.168.7.151,192.168.7.152,192.168.7.153,192.168.7.154,192.168.7.155,192.168.7.156';
const AFTER = '10.244.0.0/16,192.168.7.151,192.168.7.152,192.168.7.153,192.168.7.154,192.168.7.155';
const cluster: OutdatedService[] = [
  { service: 'RANGER', label: 'Ranger', changes: [
    { configType: 'ranger-admin-site', property: 'ranger.proxyuser.aigov-analytics.hosts', before: BEFORE, after: AFTER },
    { configType: 'ranger-admin-site', property: 'ranger.proxyuser.aigov-analytics.groups', before: null, after: 'analysts' },
  ] },
  { service: 'OZONE', label: 'Ozone', changes: [
    { configType: 'ozone-httpfs-site', property: 'httpfs.proxyuser.aigov-analytics.hosts', before: BEFORE, after: AFTER },
    { configType: 'ozone-httpfs-site', property: 'httpfs.proxyuser.aigov-analytics.groups', before: '', after: 'analysts' },
  ] },
];

/** Makes the window narrow (or not) for the components that ask. */
const windowNarrow = (narrow: boolean) => {
  window.matchMedia = ((query: string) => ({
    matches: narrow && query === NARROW_QUERY, media: query, onchange: null,
    addListener: () => undefined, removeListener: () => undefined,
    addEventListener: () => undefined, removeEventListener: () => undefined, dispatchEvent: () => false,
  })) as unknown as typeof window.matchMedia;
};

const services: OutdatedService[] = [
  { service: 'RANGER', label: 'Ranger', changes: [
    { configType: 'ranger-admin-site', property: 'ranger.proxyuser.aigov-ns.hosts', before: null, after: '10.0.0.11' },
    { configType: 'ranger-ugsync-site', property: 'ranger.usersync.group.based.role.assignment.rules',
      before: 'ROLE_SYS_ADMIN:u:admin', after: 'ROLE_SYS_ADMIN:u:admin&ROLE_ADMIN_AUDITOR:g:auditors' },
  ] },
  { service: 'OZONE', label: 'Ozone', changes: [
    { configType: 'ozone-httpfs-site', property: 'httpfs.proxyuser.aigov-ns.groups', before: null, after: 'analysts' },
  ] },
];

describe('Automatically restart outdated services', () => {
  it('asks nothing when no service would be left outdated', async () => {
    await expect(askOutdatedServiceRestarts([])).resolves.toEqual([]);
    await expect(askOutdatedServiceRestarts(undefined)).resolves.toEqual([]);
    expect(screen.queryByText(RESTART_TITLE)).not.toBeInTheDocument();
  });

  it('lists the services by their Ambari name, all ticked at first', () => {
    const onChange = jest.fn();
    render(<OutdatedServicesChoice services={services} onChange={onChange} />);

    expect(screen.getByRole('checkbox', { name: 'Ranger' })).toBeChecked();
    expect(screen.getByRole('checkbox', { name: 'Ozone' })).toBeChecked();
    expect(screen.getByRole('checkbox', { name: 'Select all' })).toBeChecked();
    expect(onChange).not.toHaveBeenCalled();
    expect(screen.getByText(/An unticked service gets its new settings without a restart/)).toBeInTheDocument();
    expect(screen.getByText(/also for changes made earlier by\s+others/)).toBeInTheDocument();
  });

  it('selects and deselects every service at once', async () => {
    const user = userEvent.setup();
    const onChange = jest.fn();
    render(<OutdatedServicesChoice services={services} onChange={onChange} />);

    await user.click(screen.getByRole('checkbox', { name: 'Select all' }));
    expect(screen.getByRole('checkbox', { name: 'Ranger' })).not.toBeChecked();
    expect(screen.getByRole('checkbox', { name: 'Ozone' })).not.toBeChecked();
    expect(onChange).toHaveBeenLastCalledWith(['RANGER', 'OZONE']);

    await user.click(screen.getByRole('checkbox', { name: 'Select all' }));
    expect(screen.getByRole('checkbox', { name: 'Ranger' })).toBeChecked();
    expect(onChange).toHaveBeenLastCalledWith([]);
  });

  it('leaves out of the restarts a service the operator unticks', async () => {
    const user = userEvent.setup();
    const onChange = jest.fn();
    render(<OutdatedServicesChoice services={services} onChange={onChange} />);

    await user.click(screen.getByRole('checkbox', { name: 'Ozone' }));

    expect(onChange).toHaveBeenLastCalledWith(['OZONE']);
    expect(declinedServices(services, new Set(['RANGER']))).toEqual(['OZONE']);
  });

  it('shows the settings that change for a service, before and after', async () => {
    const user = userEvent.setup();
    render(<OutdatedServicesChoice services={services} onChange={jest.fn()} />);
    expect(screen.queryByText('ranger.proxyuser.aigov-ns.hosts')).not.toBeInTheDocument();

    await user.click(screen.getAllByRole('button', { name: 'Show changes' })[0]);

    const table = document.querySelector('.kdps-service-changes') as HTMLElement;
    expect(within(table).getAllByRole('table')).toHaveLength(2);
    expect(within(table).getByText('ranger.proxyuser.aigov-ns.hosts')).toBeInTheDocument();
    expect(within(table).getByText('not set')).toBeInTheDocument();
    expect(within(table).getByText('10.0.0.11')).toBeInTheDocument();
    expect(within(table).getByText('ROLE_SYS_ADMIN:u:admin&ROLE_ADMIN_AUDITOR:g:auditors')).toBeInTheDocument();
    expect(within(table).queryByText('httpfs.proxyuser.aigov-ns.groups')).not.toBeInTheDocument();
  });

  it('keeps long values inside the dialog: fixed columns, values wrapping anywhere, the type once as a heading',
    async () => {
      windowNarrow(false);
      const user = userEvent.setup();
      render(<OutdatedServicesChoice services={cluster} onChange={jest.fn()} />);

      for (const b of screen.getAllByRole('button', { name: 'Show changes' })) await user.click(b);

      const tables = screen.getAllByRole('table');
      expect(tables).toHaveLength(2);
      expect(tables[0]).toHaveStyle({ width: '100%', tableLayout: 'fixed' });
      expect(within(tables[0]).getAllByRole('columnheader').map((h) => h.textContent))
        .toEqual(['Property', 'Before', 'After']);
      const before = within(tables[0]).getByText(BEFORE);
      expect(before).toHaveStyle({ overflowWrap: 'anywhere', wordBreak: 'break-word' });
      expect(before.style.fontFamily).toMatch(/monospace/);
      expect(within(tables[0]).getByText('ranger.proxyuser.aigov-analytics.hosts'))
        .toHaveStyle({ overflowWrap: 'anywhere' });
      const ranger = screen.getByRole('region', { name: 'ranger-admin-site' });
      expect(within(ranger).getAllByText('ranger-admin-site')).toHaveLength(1);
      expect(within(tables[0]).queryByText('ranger-admin-site')).not.toBeInTheDocument();
      expect(within(tables[1]).getByText('not set')).toBeInTheDocument();
      expect(ranger.parentElement).toHaveStyle({ marginInlineStart: '24px' });
      const line = screen.getByRole('checkbox', { name: 'Ranger' }).closest('.kdps-service-line') as HTMLElement;
      expect(line).toHaveStyle({ display: 'flex', flexWrap: 'nowrap' });
      expect(within(line).getByRole('button', { name: 'Hide changes' })).toBeInTheDocument();
    });

  it('stacks each change on a narrow window: property, then before, then after, no columns', async () => {
    windowNarrow(true);
    try {
      const user = userEvent.setup();
      render(<OutdatedServicesChoice services={cluster} onChange={jest.fn()} />);

      await user.click(screen.getAllByRole('button', { name: 'Show changes' })[0]);

      expect(screen.queryByRole('table')).not.toBeInTheDocument();
      const ranger = screen.getByRole('region', { name: 'ranger-admin-site' });
      const stacked = ranger.querySelectorAll('dl');
      expect(stacked).toHaveLength(2);
      expect([...stacked[0].children].map((c) => c.textContent)).toEqual([
        'ranger.proxyuser.aigov-analytics.hosts', `Before: ${BEFORE}`, `After: ${AFTER}`]);
      expect(stacked[1].textContent).toContain('Before: not set');
    } finally {
      windowNarrow(false);
    }
  });

  it('resolves to the unticked services on Continue, to null on Cancel', async () => {
    const user = userEvent.setup();
    const answer = askOutdatedServiceRestarts(services);
    expect(await screen.findByText(RESTART_TITLE)).toBeInTheDocument();
    await user.click(screen.getByRole('checkbox', { name: 'Ranger' }));
    await user.click(screen.getByRole('button', { name: 'Continue' }));
    await expect(answer).resolves.toEqual(['RANGER']);

    const cancelled = askOutdatedServiceRestarts(services);
    const cancels = await screen.findAllByRole('button', { name: 'Cancel' });
    await user.click(cancels[cancels.length - 1]);
    await expect(cancelled).resolves.toBeNull();
  });

  it('opens a dialog that follows the window width and scrolls inside', async () => {
    const answer = askOutdatedServiceRestarts(cluster);
    const body = await waitFor(() => {
      const shown = [...document.querySelectorAll<HTMLElement>('.kdps-outdated-services')]
        .find((b) => within(b).queryByRole('checkbox', { name: 'Ozone' }) && b.textContent?.includes('Ranger'));
      if (!shown || !document.contains(shown)) throw new Error('no dialog yet');
      return shown;
    });
    const dialog = body.closest('.ant-modal') as HTMLElement;
    expect(within(dialog).getByText(RESTART_TITLE)).toBeInTheDocument();
    expect(DIALOG_WIDTH).toBe('min(920px, calc(100vw - 32px))');
    // jsdom spaces out min() when it serializes it; a browser keeps it as given.
    expect(dialog.style.width.replace(/\s|\*/g, '')).toBe(DIALOG_WIDTH.replace(/\s/g, ''));
    expect(body).toHaveStyle({ overflowY: 'auto', overflowX: 'hidden' });
    expect(body.style.maxHeight).toBe('calc(100vh - 200px)');
    await userEvent.setup().click(within(dialog).getByRole('button', { name: 'Cancel' }));
    await expect(answer).resolves.toBeNull();
  });
});
