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
// Ranger's account passwords in the wizard's Configuration step: optional, and checked against Ranger's own password
// rule there, so a password Ranger would refuse stops the wizard and not the deploy.
/* eslint-disable @typescript-eslint/no-var-requires */
import { matchesPattern } from '../PropertyRenderer';

const accounts = require('../../../../../KDPS/services/RANGER/configurations/ranger-accounts.json');
const ranger = require('../../../../../KDPS/services/RANGER/service.json');

describe('Ranger account passwords', () => {
  const admin = accounts.properties.find((p: any) => p.name === 'admin_password');

  it('are optional password fields of a configuration that is never written to the release', () => {
    expect(accounts.credentials).toBe(true);
    for (const p of accounts.properties) {
      expect(p.type).toBe('password');
      expect(p.required).toBeFalsy();
      expect(p.value).toBeUndefined();
      expect(p.patternMessage).toBeTruthy();
    }
  });

  it.each(['Chosen-Pass-1', 'Abcdefg1', 'Zx9!@#$%^&*()_+'])('accept %s', (password) => {
    expect(matchesPattern(admin.pattern, password)).toBe(true);
  });

  it.each(['short1A', 'nouppercase1', 'NOLOWERCASE1', 'NoDigitHere', 'Quote"Pass1', "Quote'Pass1", 'Back\\Pass1', 'Tick`Pass1'])(
    'refuse %s, as Ranger would', (password) => {
      expect(matchesPattern(admin.pattern, password)).toBe(false);
    });

  it('each feeds a key of the Secret the chart reads the accounts from', () => {
    const secret = ranger.generatedSecrets.find((g: any) => g.key === 'accounts');
    expect(secret.values['passwords.existingSecret']).toBe('{{secretName}}');
    const fed = Object.values(secret.keys).map((k: any) => k.configProperty).filter(Boolean);
    expect(fed.sort()).toEqual(accounts.properties.map((p: any) => `ranger-accounts/${p.name}`).sort());
    // The Ranger KMS master key is never generated anew over a database that holds keys.
    expect(secret.keys['kms-master-key-password'].keptByVolume).toBe(true);
    for (const k of Object.values(secret.keys) as any[]) expect(k.adoptFrom[0].secret).toBe('{{releaseName}}-passwords');
  });

  it('a pattern that is not a regular expression rules nothing out', () => {
    expect(matchesPattern('([', 'anything')).toBe(true);
  });
});

describe('Polaris root secret', () => {
  const polarisAccounts = require('../../../../../KDPS/services/POLARIS/configurations/polaris-accounts.json');
  const polaris = require('../../../../../KDPS/services/POLARIS/service.json');
  const root = polarisAccounts.properties[0];

  it('is an optional password field of a configuration that is never written to the release', () => {
    expect(polarisAccounts.credentials).toBe(true);
    expect(root.type).toBe('password');
    expect(root.required).toBeFalsy();
    expect(matchesPattern(root.pattern, 'a-long-root-secret-01')).toBe(true);
    expect(matchesPattern(root.pattern, 'tooshort')).toBe(false);
    expect(matchesPattern(root.pattern, 'has a space in it 0001')).toBe(false);
  });

  it('feeds the Secret the chart reads the bootstrap credentials from', () => {
    const secret = polaris.generatedSecrets.find((g: any) => g.key === 'root');
    expect(secret.values['bootstrap.existingSecret']).toBe('{{secretName}}');
    expect(secret.keys['client-secret'].configProperty).toBe('polaris-accounts/root_secret');
    expect(secret.keys['client-secret'].adoptFrom[0]).toEqual({ secret: '{{releaseName}}-root', key: 'client-secret' });
    // The secret is the first key: the notice's command reads it.
    expect(Object.keys(secret.keys)[0]).toBe('client-secret');
    expect(secret.changeWith).toBe('polaris-principal');
  });
});
