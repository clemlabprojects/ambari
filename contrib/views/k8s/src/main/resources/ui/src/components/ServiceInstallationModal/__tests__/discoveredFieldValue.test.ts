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
import { discoveredFieldValue } from '../discoveredFieldValue';

describe('discoveredFieldValue', () => {
  const host = 'polaris-ns.polaris-ns.svc.cluster.local';

  it('builds a URL and a release reference from the picked Service', () => {
    expect(discoveredFieldValue('http://{host}:{port}/api/catalog', host, 8181))
      .toBe('http://polaris-ns.polaris-ns.svc.cluster.local:8181/api/catalog');
    expect(discoveredFieldValue('{namespace}/{service}', host, 8181)).toBe('polaris-ns/polaris-ns');
  });

  it('fills nothing it cannot build', () => {
    expect(discoveredFieldValue('http://{host}:{port}/', host, undefined)).toBeNull();
    expect(discoveredFieldValue('{namespace}/{service}', 'not-a-service', 8181)).toBeNull();
  });
});
