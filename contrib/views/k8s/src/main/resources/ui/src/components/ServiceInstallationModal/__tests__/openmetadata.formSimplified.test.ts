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
// The OpenMetadata wizard asks for what KDPS cannot find, and nothing else: the directory comes from the security
// profile (chart 1.13.48 reads the profile's values), and in the ingestion sections the fields that override what KDPS
// finds or creates are in a collapsed group under each switch.
/* eslint-disable @typescript-eslint/no-var-requires */
const svc = require('../../../../../KDPS/services/OPENMETADATA/service.json');

const group = (name: string): any => svc.form.find((f: any) => f.name === name);
const names = (fields: any[]): string[] => fields.map((f: any) => f.name);

describe('OpenMetadata wizard form', () => {
  it('asks nothing about the directory a security profile gives', () => {
    const asked = names(group('authenticationConfig').fields).filter(n => n.startsWith('global.security.auth.ldap.'));
    // The e-mail attribute is the one LDAP setting a profile does not carry.
    expect(asked).toEqual(['global.security.auth.ldap.mailAttribute']);
    expect(names(group('authenticationConfig').fields).filter(n => n.startsWith('global.security.auth.ad.'))).toEqual([]);
  });

  it.each([
    ['atlasFederation', ['atlasFederation.enabled', 'atlasFederation.allowFileAuth', 'atlasFederationAdvanced']],
    ['baseIngestion', ['baseIngestion.hiveEnabled', 'baseIngestionHiveAdvanced', 'baseIngestion.trinoEnabled', 'baseIngestionTrinoAdvanced']],
    ['rangerTagSync', ['rangerTagSyncEnabled', 'rangerTagSyncAdvanced']],
  ])('%s shows its switches, the rest is in a collapsed group', (name, expected) => {
    const fields = group(name as string).fields;
    expect(names(fields)).toEqual(expected);
    for (const f of fields.filter((x: any) => x.type === 'group')) {
      expect(f.collapsed).toBe(true);
      // Shown only once its switch is on, and no field in it is required: left closed, the deploy goes through.
      expect(f.condition?.value).toBe(true);
      expect(f.fields.length).toBeGreaterThan(0);
      expect(f.fields.filter((x: any) => x.required)).toEqual([]);
    }
  });

  it('keeps the chart that reads the profile directory', () => {
    const [major, minor, patch] = svc.version.split('.').map(Number);
    expect([major, minor]).toEqual([1, 13]);
    expect(patch).toBeGreaterThanOrEqual(48);
  });
});
