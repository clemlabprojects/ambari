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
import { render, screen, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import {
  askOutdatedServiceRestarts, declinedServices, OutdatedServicesChoice, RESTART_TITLE, type OutdatedService,
} from '../outdatedServices';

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

    const table = screen.getByRole('table');
    expect(within(table).getByText('ranger.proxyuser.aigov-ns.hosts')).toBeInTheDocument();
    expect(within(table).getByText('(not set)')).toBeInTheDocument();
    expect(within(table).getByText('10.0.0.11')).toBeInTheDocument();
    expect(within(table).getByText('ROLE_SYS_ADMIN:u:admin&ROLE_ADMIN_AUDITOR:g:auditors')).toBeInTheDocument();
    expect(within(table).queryByText('httpfs.proxyuser.aigov-ns.groups')).not.toBeInTheDocument();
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
});
