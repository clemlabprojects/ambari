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
import { applyFormDefaults, buildChartValues } from '../../ServiceInstallationModal/chartValues';
import { formatStorage, formWithoutStorageStep, storageStepForm, storageTotals } from '../storageStep';

/**
 * The volumes of a release are set at the wizard's Storage step, from the REAL OpenMetadata service.json: the group
 * marked for that step leaves the chart step, its sizes add up, and the values still reach the chart.
 */
const def = JSON.parse(fs.readFileSync(
  path.join(__dirname, '../../../../../KDPS/services/OPENMETADATA/service.json'), 'utf8'));

const names = (form: any[]): string[] =>
  form.flatMap((f: any) => (f.type === 'group' ? names(f.fields || []) : [f.name]));

const defaults = () => {
  const form: any = { releaseName: 'rel', namespace: 'proj' };
  applyFormDefaults(def.form, form);
  return form;
};

describe('OpenMetadata volumes at the Storage step', () => {
  it('shows the volume group at the Storage step only, open', () => {
    const storage = storageStepForm(def.form);
    expect(storage.map((g: any) => g.name)).toEqual(['storageConfig']);
    expect(storage[0].collapsed).toBe(false);
    const chartStep = names(formWithoutStorageStep(def.form));
    names(storage).forEach((n) => expect(chartStep).not.toContain(n));
    expect(chartStep).toContain('ingress.enabled');
  });

  it('adds up the sizes, the bundled Airflow apart', () => {
    const totals = storageTotals(def.form, defaults());
    expect(formatStorage(totals.always)).toBe('80Gi');
    expect(formatStorage(totals.optional)).toBe('11Gi');
    expect(totals.unreadable).toEqual([]);
  });

  it('follows what is typed, and names a size it cannot read', () => {
    const form = defaults();
    form.postgresql.storage.size = '10Gi';
    form.opensearch.storage.size = '20 gigas';
    const totals = storageTotals(def.form, form);
    expect(formatStorage(totals.always)).toBe('10Gi');
    expect(totals.unreadable).toEqual(['OpenSearch: size']);
  });

  it('sends every volume to the chart', () => {
    const form = defaults();
    form.postgresql.storage.size = '10Gi';
    form.dependencies.enabled = true;
    form.dependencies.airflow.dags.persistence.accessMode = 'ReadWriteMany';
    form.dependencies.airflow.dags.persistence.storageClassName = 'file';
    const values = buildChartValues({
      form: def.form, bindings: def.bindings, variables: def.variables, formValues: form,
      platform: 'openshift', chartVersion: def.version, retiredValues: def.retiredValues,
    });
    expect(values.postgresql.primary.persistence.size).toBe('10Gi');
    expect(values.opensearch.persistence.size).toBe('30Gi');
    expect(values.dependencies.airflow.postgresql.primary.persistence.size).toBe('10Gi');
    expect(values.dependencies.airflow.postgresql.primary.persistence.storageClass).toBeUndefined();
    expect(values.dependencies.airflow.dags.persistence).toEqual(
      { size: '1Gi', storageClassName: 'file', accessMode: 'ReadWriteMany' });
  });
});
