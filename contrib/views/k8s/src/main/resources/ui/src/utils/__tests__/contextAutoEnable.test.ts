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
import { autoEnableFields, contextProvides, planContextAutoEnable, AutoEnableMemory } from '../contextAutoEnable';

/**
 * The wizard opens on the default platform context and switches on the toggles that context can serve (the Hive and
 * Iceberg catalogs on an Ambari-managed cluster). An operator who then picks a context without Hive or Polaris must
 * not be left with those toggles on: the deploy would plan a catalog the context cannot give.
 */
describe('toggles a platform context switches on', () => {
  const trino = JSON.parse(fs.readFileSync(
    path.join(__dirname, '../../../../KDPS/services/TRINO/service.json'), 'utf8'));
  const fields = autoEnableFields(trino.form);
  const managed = { 'hive.metastoreUri': 'thrift://m:9083', 'polaris.restUri': 'http://p:8181/api/catalog', 'kerberos.realm': 'R' };
  const kdcOnly = { 'kerberos.realm': 'IPA.EXAMPLE.COM', 'kerberos.kdcHost': 'ipa.example.com' };
  const memory = (): AutoEnableMemory => ({ applied: new Set(), switchedOn: new Set() });

  it('finds the Trino catalog toggles in the real definition', () => {
    const names = fields.map((f) => f.name);
    expect(names).toContain('hiveCatalog.enabled');
    expect(names).toContain('icebergCatalog.enabled');
  });

  it('switches them on for a context that provides Hive and Polaris, once', () => {
    const m = memory();
    const first = planContextAutoEnable(fields, managed, 'default', m);
    expect(first.enable).toEqual(expect.arrayContaining(['hiveCatalog.enabled', 'icebergCatalog.enabled']));
    expect(first.disable).toEqual([]);
    // Once per context: a toggle the operator switched off afterwards stays off.
    expect(planContextAutoEnable(fields, managed, 'default', m)).toEqual({ enable: [], disable: [] });
  });

  it('switches them off again when the operator picks a context without Hive or Polaris', () => {
    const m = memory();
    planContextAutoEnable(fields, managed, 'default', m);
    const second = planContextAutoEnable(fields, kdcOnly, 'dev21-ipa', m);
    expect(second.enable).toEqual([]);
    expect(second.disable).toEqual(expect.arrayContaining(['hiveCatalog.enabled', 'icebergCatalog.enabled']));
    // Nothing left to undo on a third context of the same kind.
    expect(planContextAutoEnable(fields, kdcOnly, 'samba-ad', m).disable).toEqual([]);
  });

  it('switches them on again when the operator comes back to the first context', () => {
    const m = memory();
    planContextAutoEnable(fields, managed, 'default', m);
    planContextAutoEnable(fields, kdcOnly, 'dev21-ipa', m);
    expect(planContextAutoEnable(fields, managed, 'default', m).enable)
      .toEqual(expect.arrayContaining(['hiveCatalog.enabled', 'icebergCatalog.enabled']));
  });

  it('never switches off a toggle it did not switch on', () => {
    // The wizard opened on the context without Hive: whatever is on, the operator set.
    expect(planContextAutoEnable(fields, kdcOnly, 'dev21-ipa', memory())).toEqual({ enable: [], disable: [] });
  });

  it('leaves alone the values of a release being upgraded', () => {
    const m = memory();
    const keep = new Set(['hiveCatalog.enabled']);
    expect(planContextAutoEnable(fields, managed, 'default', m, keep).enable).not.toContain('hiveCatalog.enabled');
    expect(planContextAutoEnable(fields, kdcOnly, 'dev21-ipa', m, keep).disable).not.toContain('hiveCatalog.enabled');
  });

  it('needs every capability of a list, and a non-blank value', () => {
    expect(contextProvides({ 'ranger.url': 'https://r', 'atlas.url': 'https://a' }, ['ranger', 'atlas'])).toBe(true);
    expect(contextProvides({ 'ranger.url': 'https://r' }, ['ranger', 'atlas'])).toBe(false);
    expect(contextProvides({ 'hive.metastoreUri': ' ' }, 'hive')).toBe(false);
    expect(contextProvides({ 'hivex.metastoreUri': 'x' }, 'hive')).toBe(false);
  });
});
