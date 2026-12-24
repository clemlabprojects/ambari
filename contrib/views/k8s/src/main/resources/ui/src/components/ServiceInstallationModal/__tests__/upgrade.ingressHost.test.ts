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
import * as fs from 'fs';
import * as path from 'path';
import { deepMerge } from '../bindings';
import { applyFormDefaults, buildChartValues, seedIngressHostFields } from '../chartValues';
import { upgradeChartFormValues } from '../ingressTls';

const SERVICES = path.join(__dirname, '../../../../../KDPS/services');
const copy = (v: any) => JSON.parse(JSON.stringify(v));

/** The services whose Hostname field is written to ingress.hosts, whatever service is added later. */
const defs = fs.readdirSync(SERVICES)
  .filter((s) => fs.existsSync(path.join(SERVICES, s, 'service.json')))
  .map((s) => [s, JSON.parse(fs.readFileSync(path.join(SERVICES, s, 'service.json'), 'utf8'))] as [string, any])
  .filter(([, d]) => JSON.stringify(d.bindings || []).includes('"ingress.hosts[]"'));

describe.each(defs)('%s: the hostname on Upgrade/Config', (svc, def) => {
  const build = (form: any, upgrade: boolean) => buildChartValues({
    form: def.form, bindings: def.bindings, variables: def.variables, formValues: upgradeChartFormValues(form, upgrade),
    platform: 'openshift', chartVersion: def.version, retiredValues: def.retiredValues,
  });
  const defaults = () => {
    const form: any = {};
    applyFormDefaults(def.form, form);
    return Object.assign(form, { releaseName: 'rel', namespace: 'proj' });
  };
  const install = (ingress: any) => {
    const form = defaults();
    form.ingress = { ...form.ingress, enabled: true, tlsMode: 'signedByCompanyCA', ...ingress };
    return build(form, false);
  };
  /** The wizard's upgrade form: the defaults, the deployed values over them, then the fields read back. */
  const upgradeForm = (deployed: any) => {
    const form = defaults();
    deepMerge(form, copy(deployed));
    seedIngressHostFields(form, deployed);
    return form;
  };
  const hosts = (v: any) => v.ingress.hosts.map((h: any) => h.host);

  it('replaces the previous one: the charts expose the first entry on an OpenShift Route', () => {
    const form = upgradeForm(install({ host: 'old.example.com' }));
    expect(form.ingress.host).toBe('old.example.com');
    form.ingress.host = 'new.example.com';
    expect(hosts(build(form, true))).toEqual(['new.example.com']);
  });

  it('cleans up a release an earlier version left with both', () => {
    const deployed = install({ host: 'old.example.com' });
    deployed.ingress.hosts.push({ ...copy(deployed.ingress.hosts[0]), host: 'new.example.com' });
    const form = upgradeForm(deployed);
    form.ingress.host = 'new.example.com';
    expect(hosts(build(form, true))).toEqual(['new.example.com']);
  });

  it('changes nothing when neither the hostname nor the path is edited', () => {
    const deployed = install({ host: 'old.example.com', path: '/data' });
    expect(build(upgradeForm(deployed), true).ingress.hosts).toEqual(deployed.ingress.hosts);
  });
});

it('covers the services that have a Hostname field', () => {
  expect(defs.map(([s]) => s)).toEqual(expect.arrayContaining(['OPENMETADATA', 'POLARIS', 'RANGER', 'SUPERSET', 'TRINO']));
});
