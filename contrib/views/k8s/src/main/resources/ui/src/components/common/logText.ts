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
const HEARTBEAT = ' Still running...';

/**
 * Replaces each run of heartbeat lines of an operation log by its first one, saying how many there were and until
 * when: a Helm install that takes ten minutes writes three hundred of them. The server does the same for downloads.
 */
export function collapseHeartbeats(log: string): string {
  if (!log.includes(HEARTBEAT)) return log;
  const out: string[] = [];
  let first = '';
  let last = '';
  let run = 0;
  const flush = () => {
    if (run === 1) out.push(first);
    else if (run > 1) out.push(`${first} (${run} checks, until ${last.split(' ')[0]})`);
    run = 0;
  };
  for (const line of log.split('\n')) {
    if (line.endsWith(HEARTBEAT)) {
      if (run === 0) first = line;
      last = line;
      run += 1;
      continue;
    }
    flush();
    out.push(line);
  }
  flush();
  return out.join('\n');
}
