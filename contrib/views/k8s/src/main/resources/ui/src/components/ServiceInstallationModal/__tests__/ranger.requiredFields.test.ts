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
import { applyFormDefaults } from '../chartValues';
import { requiredFieldErrors } from '../requiredUnless';

/**
 * The REAL RANGER/service.json: the Atlas URL of TagSync is required only while TagSync is on and reads from Atlas.
 * With TagSync off, a wizard left at its defaults (Atlas source ticked) used to stop on "Atlas URL: this field is
 * required." — the hidden field still counted.
 */
const def = JSON.parse(fs.readFileSync(
  path.join(__dirname, '../../../../../KDPS/services/RANGER/service.json'), 'utf8'));

const install = (overrides: Record<string, any> = {}): any => {
  const values: any = { releaseName: 'ranger-kdps', namespace: 'ranger-ns' };
  applyFormDefaults(def.form, values);
  for (const [k, v] of Object.entries(overrides)) {
    const parts = k.split('.');
    let o = values;
    parts.slice(0, -1).forEach(p => { o[p] = o[p] ?? {}; o = o[p]; });
    o[parts[parts.length - 1]] = v;
  }
  return values;
};

const atlasErrors = (values: any) => requiredFieldErrors(def.form, values, 'openshift').filter(e => e.includes('Atlas URL'));

describe('Ranger: the Atlas URL of TagSync', () => {
  it('is not asked for while TagSync is off', () => {
    expect(atlasErrors(install())).toEqual([]);
  });

  it('is asked for once TagSync reads from Atlas', () => {
    expect(atlasErrors(install({ 'tagsync.enabled': true }))).toHaveLength(1);
  });

  it('is not asked for when TagSync does not read from Atlas', () => {
    expect(atlasErrors(install({ 'tagsync.enabled': true, 'tagsync.atlasRest.enabled': false }))).toEqual([]);
  });

  it('is satisfied once given', () => {
    expect(atlasErrors(install({ 'tagsync.enabled': true, 'tagsync.atlasRest.endpoint': 'https://atlas:21443' }))).toEqual([]);
  });
});
