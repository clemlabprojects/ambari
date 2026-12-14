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
import { collapseHeartbeats } from '../logText';

describe('collapseHeartbeats', () => {
  it('keeps one line for a run of heartbeats, with how many and until when', () => {
    const log = [
      '2026-12-13T16:40:00Z Installing release: polaris-ns',
      '2026-12-13T16:40:02Z Still running...',
      '2026-12-13T16:40:04Z Still running...',
      '2026-12-13T16:40:06Z Still running...',
      '2026-12-13T16:40:07Z Step failed: job failed',
      '2026-12-13T16:40:09Z Still running...',
      '',
    ].join('\n');
    expect(collapseHeartbeats(log).split('\n')).toEqual([
      '2026-12-13T16:40:00Z Installing release: polaris-ns',
      '2026-12-13T16:40:02Z Still running... (3 checks, until 2026-12-13T16:40:06Z)',
      '2026-12-13T16:40:07Z Step failed: job failed',
      '2026-12-13T16:40:09Z Still running...',
      '',
    ]);
  });

  it('leaves a log without heartbeats as it is', () => {
    expect(collapseHeartbeats('a\nb\n')).toBe('a\nb\n');
  });
});
