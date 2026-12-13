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
import * as fs from 'fs';
import * as path from 'path';
import { render, screen, waitFor } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { Button, Form } from 'antd';
import DynamicFormField from '../DynamicFormField';
import ExternalAuthTargetField from '../ExternalAuthTargetField';
import { ContextLinkedFieldsContext, ExternalAuthTargetsContext, ResolvedContextValuesContext } from '../ExternalAuthTargetsContext';
import { applyAuthCascadeToFields } from '..';

jest.mock('../../../api/client', () => ({
  getClusterCapabilities: jest.fn(() => Promise.resolve({ platform: 'kubernetes' })),
}));
// The installation modal (for its auth cascade) pulls in the service icons and a tar reader, which jest does not load.
jest.mock('../../../assets/services', () => ({ serviceIcon: () => '' }));
jest.mock('js-untar', () => ({ untar: jest.fn() }));

const trino = JSON.parse(fs.readFileSync(path.join(__dirname, '../../../../../KDPS/services/TRINO/service.json'), 'utf8'));
const trinoField = (name: string): any => {
  const find = (list: any[]): any => list.map(f => (f.name === name ? f : Array.isArray(f.fields) ? find(f.fields) : undefined))
    .find(Boolean);
  return find(trino.form);
};

/** A field's description waits behind the ⓘ next to its label; only what the person must read now stays in the form. */
const renderForm = (fields: any[], linked: string[] = []) => render(
  <ContextLinkedFieldsContext.Provider value={new Set(linked)}>
    <Form>
      {fields.map(f => <DynamicFormField key={f.name} field={f} />)}
      <Button htmlType="submit">Next</Button>
    </Form>
  </ContextLinkedFieldsContext.Provider>
);

// Tooltips open after a delay and antd renders slowly in jsdom: the whole suite running at once needs more than 5 s.
jest.setTimeout(30000);

describe('DynamicFormField descriptions behind the info icon', () => {
  it('a field with a description gets the icon, and the description shows only on keyboard focus or hover', async () => {
    const user = userEvent.setup();
    renderForm([{ name: 'ingress.path', label: 'HTTP path', type: 'string', help: "Base path, usually '/'." }]);

    expect(screen.queryByText("Base path, usually '/'.")).not.toBeInTheDocument();
    const icon = screen.getByRole('img', { name: 'More about HTTP path' });

    await user.tab();
    expect(icon).toHaveFocus();
    expect(await screen.findByText("Base path, usually '/'.")).toBeInTheDocument();
  });

  it('the tooltip shows the description and its details once each, and a select gets the icon too', async () => {
    const user = userEvent.setup();
    renderForm([
      { name: 'ingress.host', label: 'Hostname (DNS)', type: 'string',
        help: 'Public DNS name of the service.', helpMore: 'On OpenShift it must sit under the ingress domain.' },
      { name: 'mode', label: 'Mode', type: 'select', help: 'Same text.', helpMore: 'Same text.',
        options: [{ value: 'a', label: 'A' }] },
    ]);

    expect(screen.queryByText(/Public DNS name of the service\./)).not.toBeInTheDocument();
    await user.hover(screen.getByRole('img', { name: 'More about Hostname (DNS)' }));
    const tip = await screen.findByText(/Public DNS name of the service\./);
    expect(tip.textContent).toBe('Public DNS name of the service.\n\nOn OpenShift it must sit under the ingress domain.');

    await user.hover(screen.getByRole('img', { name: 'More about Mode' }));
    expect((await screen.findByText('Same text.')).textContent).toBe('Same text.');
  });

  it("a field's validation error still shows under it", async () => {
    const user = userEvent.setup();
    renderForm([{ name: 'catalog', label: 'Catalog', type: 'string', required: true, help: 'The catalog to read.' }]);

    await user.click(screen.getByRole('button', { name: 'Next' }));
    expect(await screen.findByText("Field 'Catalog' is required.")).toBeInTheDocument();
    expect(screen.queryByText('The catalog to read.')).not.toBeInTheDocument();
  });

  it("a refusal and a field's lock reason stay visible", async () => {
    renderForm([
      { name: 'writes', label: 'Allow writes', type: 'boolean', help: 'Lets people write.', error: 'The warehouse refuses writes.' },
      { name: 'groups', label: 'Groups', type: 'string', disabled: true, help: 'Who may sign in.', notice: 'Only a KDPS administrator may change it.' },
    ]);

    expect(screen.getByText('The warehouse refuses writes.')).toBeInTheDocument();
    expect(screen.getByText('Only a KDPS administrator may change it.')).toBeInTheDocument();
    expect(screen.queryByText('Lets people write.')).not.toBeInTheDocument();
    expect(screen.queryByText('Who may sign in.')).not.toBeInTheDocument();
  });

  it('a field tied to the platform context carries no explanatory sentence', () => {
    renderForm([{ name: 'atlasFederation.enabled', label: 'Federate Atlas', type: 'boolean', help: 'Reads Atlas.' }],
      ['atlasFederation.enabled']);

    expect(screen.getByText('Federate Atlas')).toBeInTheDocument();
    expect(document.body.textContent).not.toMatch(/Depends on the selected/);
  });

  it("a collapsed group's description moves behind the icon next to its title", async () => {
    const user = userEvent.setup();
    renderForm([{ name: 'tuning', label: 'Advanced', type: 'group', collapsed: true,
      help: 'Usually leave blank.', fields: [] }]);

    expect(screen.queryByText(/Usually leave blank/)).not.toBeInTheDocument();
    await user.hover(screen.getByRole('img', { name: 'More about Advanced' }));
    await waitFor(() => expect(screen.getByText('Usually leave blank.')).toBeInTheDocument());
  });

  it("a checkbox's lock reason stays visible under it, with a refusal when there is one", () => {
    renderForm([
      { name: 'tls.https.enabled', label: 'Enable internal HTTPS', type: 'boolean', disabled: true,
        help: 'Trino serves HTTPS itself.', notice: 'Kept on: needed when groups come from a directory.' },
      { name: 'hiveCatalog.allowWrites', label: 'Allow writes', type: 'boolean', disabled: true,
        notice: 'Only a KDPS administrator may change it.', error: 'The warehouse refuses writes.' },
    ]);

    expect(screen.getByText('Kept on: needed when groups come from a directory.')).toBeInTheDocument();
    expect(screen.queryByText('Trino serves HTTPS itself.')).not.toBeInTheDocument();
    expect(screen.getByText('Only a KDPS administrator may change it.')).toBeInTheDocument();
    expect(screen.getByText('The warehouse refuses writes.')).toBeInTheDocument();
  });

  it("Trino's two consequence lines are in view without hover, and not repeated behind the icon", async () => {
    const user = userEvent.setup();
    const hive = trinoField('hiveCatalog.enabled');
    // Shown with Ranger access control only: the condition is left out here.
    const people = { ...trinoField('ui_trino_people_groups'), condition: undefined };
    render(
      <Form>
        <DynamicFormField field={hive} />
        <DynamicFormField field={people} />
      </Form>
    );

    expect(screen.getByText(hive.consequence)).toBeInTheDocument();
    expect(screen.getByText(people.consequence)).toBeInTheDocument();
    expect(screen.getByText(/Hive's own policies for people do not apply through Trino/)).toBeInTheDocument();
    expect(screen.getByText("Blank: only Trino's own accounts may run queries.")).toBeInTheDocument();
    expect(screen.queryByText(/Comma-separated groups/)).not.toBeInTheDocument();

    await user.hover(screen.getByRole('img', { name: 'More about Groups of people who use this Trino' }));
    const tip = await screen.findByText(/Comma-separated groups/);
    expect(tip.textContent).not.toContain(people.consequence);
  });

  it('a consequence line and a validation error both show', async () => {
    const user = userEvent.setup();
    renderForm([{ name: 'groups', label: 'Groups', type: 'string', required: true, consequence: 'Blank: nobody may query.' }]);

    await user.click(screen.getByRole('button', { name: 'Next' }));
    expect(await screen.findByText("Field 'Groups' is required.")).toBeInTheDocument();
    expect(screen.getByText('Blank: nobody may query.')).toBeInTheDocument();
  });

  it('a lock reason survives on an unresolved field under an external context', () => {
    render(
      <ResolvedContextValuesContext.Provider value={{ kind: 'EXTERNAL', resolvedFields: {} }}>
        <Form>
          <DynamicFormField field={{ name: 'hive.uri', label: 'Hive address', type: 'context-resolved',
            contextField: 'hive.hs2HostPort', notice: 'Only a KDPS administrator may change it.' } as any} />
        </Form>
      </ResolvedContextValuesContext.Provider>
    );

    expect(screen.getByText(/External context — provide this value/)).toBeInTheDocument();
    expect(screen.getByText('Only a KDPS administrator may change it.')).toBeInTheDocument();
  });

  it("the security profile's choice keeps a lock reason already on the field", () => {
    const [f] = applyAuthCascadeToFields(
      [{ name: 'auth.mode', label: 'Auth', type: 'select', help: 'How people sign in.', notice: 'Only a KDPS administrator may change it.' } as any],
      { field: 'auth.mode', value: 'ldap', locked: true, label: 'LDAP (AD profile)' });

    expect((f as any).notice).toBe('LDAP (AD profile) — Only a KDPS administrator may change it.');
    expect((f as any).help).toBe('How people sign in.');
  });

  it("an external service's authentication method shows its required error", async () => {
    const user = userEvent.setup();
    render(
      <ExternalAuthTargetsContext.Provider value={{ hive: { label: 'Hive', modeField: 'hive.authMode',
        authModes: { kerberos: { label: 'Kerberos', secretField: 'hive.secret', secretKeys: ['keytab'] } } } as any }}>
        <Form>
          <ExternalAuthTargetField field={{ name: 'hiveAuth', label: 'Hive authentication', type: 'external-auth-target', target: 'hive' } as any} />
          <Button htmlType="submit">Next</Button>
        </Form>
      </ExternalAuthTargetsContext.Provider>
    );

    await user.click(screen.getByRole('button', { name: 'Next' }));
    expect(await screen.findByText('Pick an authentication method for the external service.')).toBeInTheDocument();
    expect(screen.queryByText(/Select how KDPS should authenticate/)).not.toBeInTheDocument();
  });
});
