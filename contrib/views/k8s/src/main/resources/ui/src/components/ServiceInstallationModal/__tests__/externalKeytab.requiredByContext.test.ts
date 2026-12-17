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
// A keytab made elsewhere is asked for only when KDPS cannot issue one itself: the context uses Kerberos, is not the
// managed cluster, and holds no KDC account. With a KDC account KDPS creates the principal and its keytab, as on the
// managed cluster.
/* eslint-disable @typescript-eslint/no-var-requires */
import { requiredByContextOf } from '../DynamicFormField';

const rule = { field: 'kerberos.enabled', equals: 'true', unlessContext: 'kerberos.kdcAccount' };
const kerberized = (kind: string) => ({ value: 'true', kind, resolved: true });
const none = { resolved: false };
const kdcAccount = { value: 'true', resolved: true };

describe('external keytab Secret', () => {
  it('is required on an external Kerberos context that holds no KDC account', () => {
    expect(requiredByContextOf(rule, kerberized('EXTERNAL'), none)).toBe(true);
    expect(requiredByContextOf(rule, kerberized('CDP'), none)).toBe(true);
  });

  it('is optional once the context holds a KDC account: KDPS issues the keytab', () => {
    expect(requiredByContextOf(rule, kerberized('EXTERNAL'), kdcAccount)).toBe(false);
    expect(requiredByContextOf(rule, kerberized('CDP'), kdcAccount)).toBe(false);
  });

  it('is never required on the managed cluster, nor without Kerberos or a context', () => {
    expect(requiredByContextOf(rule, kerberized('MANAGED'), none)).toBe(false);
    expect(requiredByContextOf(rule, { value: 'false', kind: 'EXTERNAL', resolved: true }, none)).toBe(false);
    expect(requiredByContextOf(rule, { resolved: false }, none)).toBe(false);
    expect(requiredByContextOf(undefined, kerberized('EXTERNAL'), none)).toBe(false);
  });

  it.each(['TRINO', 'SUPERSET', 'OPENMETADATA'])('%s lifts the requirement for a context with a KDC account', (svc) => {
    const text = JSON.stringify(require(`../../../../../KDPS/services/${svc}/service.json`));
    const rules = text.match(/"requiredWhenContext":\{[^}]*\}/g) || [];
    expect(rules.length).toBe(1);
    expect(JSON.parse(`{${rules[0]}}`).requiredWhenContext.unlessContext).toBe('kerberos.kdcAccount');
  });
});
