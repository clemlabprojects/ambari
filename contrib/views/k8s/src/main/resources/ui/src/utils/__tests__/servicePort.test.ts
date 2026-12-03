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
import { pickServicePort } from '../servicePort';

/**
 * Superset's "Connect to Trino" picker filled the first port of the coordinator Service, 8080, for a Trino that
 * serves HTTPS on 8443: every authenticated mode then failed with "SSL: WRONG_VERSION_NUMBER".
 */
describe('port a discovery field fills in', () => {
  const tlsTrino = { value: 'trino.analytics.svc.cluster.local', port: '8080', namedPorts: 'http:8080,https:8443,jmx-exporter:5556' };
  const plainTrino = { value: 'trino.analytics.svc.cluster.local', port: '8080', namedPorts: 'http:8080,jmx-exporter:5556' };

  it('takes the https port of a Trino that has one, when the field prefers it', () => {
    expect(pickServicePort(tlsTrino, 'https')).toBe(8443);
  });

  it('keeps the first port of a Trino without TLS', () => {
    expect(pickServicePort(plainTrino, 'https')).toBe(8080);
  });

  it('keeps the first port for a field that prefers none, and for an older server that names no port', () => {
    expect(pickServicePort(tlsTrino)).toBe(8080);
    expect(pickServicePort({ value: 'x', port: '8080' }, 'https')).toBe(8080);
  });

  it('fills nothing when the Service has no usable port', () => {
    expect(pickServicePort({ value: 'x' }, 'https')).toBeUndefined();
    expect(pickServicePort(undefined, 'https')).toBeUndefined();
    expect(pickServicePort({ value: 'x', port: 'abc', namedPorts: 'https:abc' }, 'https')).toBeUndefined();
  });

  it("is what Superset's Trino picker asks for", () => {
    const superset = JSON.parse(fs.readFileSync(
      path.join(__dirname, '../../../../KDPS/services/SUPERSET/service.json'), 'utf8'));
    const find = (fields: any[]): any => {
      for (const f of fields || []) {
        if (f?.name === 'trinoConnection') return f;
        const inner = find(f?.fields);
        if (inner) return inner;
      }
      return undefined;
    };
    const picker = find(superset.form.flatMap((s: any) => (s.fields ? [s, ...s.fields] : [s])));
    expect(picker.preferPortName).toBe('https');
    expect(picker.targetPort).toBe('ui_trino_port');
  });
});
