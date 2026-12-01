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

/**
 * The wizard knows the service definition several requests before it sets its initial values, which replace every
 * value. An effect that switches a toggle on from the definition (the context's capabilities, the cluster's, the
 * advisor's advice) must wait for those values: run earlier, its change was overwritten and, being applied once per
 * context, never made again. On the default context every auto-enabled toggle stayed off.
 */
describe('ServiceWizardPage: toggles switched on from the definition', () => {
  const page = fs.readFileSync(path.join(__dirname, '../ServiceWizardPage.tsx'), 'utf8');

  /** The effect whose body holds the marker: its first guard and its dependencies. */
  const effectWith = (marker: string) => {
    const at = page.indexOf(marker);
    expect(at).toBeGreaterThan(0);
    const start = page.lastIndexOf('useEffect(() => {', at);
    const deps = /\n  \}, \[([^\]]*)\]\);/.exec(page.slice(at));
    expect(deps).not.toBeNull();
    const guard = /if \(([^)]*)\) return;/.exec(page.slice(start, at));
    return { guard: guard ? guard[1] : '', deps: deps![1].split(',').map(d => d.trim()) };
  };

  it.each([
    ['the context capabilities', 'f.autoEnableWhenContext && f.name'],
    ['the cluster capabilities', 'f.autoEnableWhenCapability && f.name'],
    ['the advisor', 'getContextAdvice(selectedCtxId'],
  ])('waits for the initial values before applying %s', (_what, marker) => {
    const effect = effectWith(marker);
    expect(effect.guard).toContain('loading');
    expect(effect.deps).toContain('loading');
  });

  it('sets the initial values before it stops loading', () => {
    const initial = page.indexOf('setInstallValues(initial);');
    expect(initial).toBeGreaterThan(0);
    expect(page.indexOf('finally { setLoading(false); }', initial)).toBeGreaterThan(initial);
  });
});
