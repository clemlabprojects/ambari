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
import { groupHoldsRequiredByContext, requiredByContextOf } from '../DynamicFormField';
import { needsOneOfErrors } from '../requiredUnless';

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

describe('a collapsed group', () => {
  const om = require('../../../../../KDPS/services/OPENMETADATA/service.json');
  const hiveAdvanced = om.form.find((f: any) => f.name === 'baseIngestion').fields
    .find((f: any) => f.name === 'baseIngestionHiveAdvanced');
  const kerberized = { 'hive.authMode': 'kerberos' };

  it('starts open when it holds a keytab field the context makes mandatory', () => {
    expect(groupHoldsRequiredByContext(hiveAdvanced.fields, { kind: 'EXTERNAL', resolvedFields: kerberized })).toBe(true);
  });

  it('stays closed when KDPS issues the keytab, on the managed cluster, or without a context', () => {
    expect(groupHoldsRequiredByContext(hiveAdvanced.fields,
      { kind: 'EXTERNAL', resolvedFields: { ...kerberized, 'kerberos.kdcAccount': 'true' } })).toBe(false);
    expect(groupHoldsRequiredByContext(hiveAdvanced.fields, { kind: 'MANAGED', resolvedFields: kerberized })).toBe(false);
    expect(groupHoldsRequiredByContext(hiveAdvanced.fields, undefined)).toBe(false);
  });
});

describe("Ranger 'Read audit from Solr'", () => {
  const ranger = require('../../../../../KDPS/services/RANGER/service.json');
  const on = { admin: { audit: { enabled: true } } };

  it('is off unless the platform context has a Ranger', () => {
    const text = JSON.stringify(ranger.form);
    expect(text).toContain('"name":"admin.audit.enabled"');
    const field = JSON.parse(text.match(/\{"name":"admin\.audit\.enabled"[^]*?"needsOneOf":\{[^}]*\}\}/)![0]);
    expect(field.defaultValue).toBe(false);
    expect(field.autoEnableWhenContext).toBe('ranger');
  });

  it('is refused at Chart Settings when it is on with no Solr to read', () => {
    const errors = needsOneOfErrors(ranger.form, on, {});
    expect(Object.keys(errors)).toEqual(['admin.audit.enabled']);
    expect(errors['admin.audit.enabled']).toContain('no Solr to read');
    expect(needsOneOfErrors(ranger.form, on, undefined)).toEqual(errors);
  });

  it('passes with the Solr of the context, a typed one, or the switch off', () => {
    expect(needsOneOfErrors(ranger.form, on, { 'ranger.auditSolrZookeepers': 'zk1:2181/infra-solr' })).toEqual({});
    expect(needsOneOfErrors(ranger.form, on, { 'ranger.auditSolrUrls': 'http://solr:8886/solr' })).toEqual({});
    expect(needsOneOfErrors(ranger.form,
      { admin: { audit: { enabled: true, solr: { urls: 'http://solr:8886/solr' } } } }, {})).toEqual({});
    expect(needsOneOfErrors(ranger.form, { admin: { audit: { enabled: false } } }, {})).toEqual({});
  });
});
