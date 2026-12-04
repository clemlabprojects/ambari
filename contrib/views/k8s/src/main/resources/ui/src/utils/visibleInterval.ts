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

/**
 * Runs {@code task} every {@code periodMs} while the page is visible, and not at all while it is hidden.
 *
 * <p>A page left open in a background tab keeps its timers: every such tab of every operator went on polling the
 * Ambari server for a status nobody was looking at. Here the timer stops when the tab is hidden. When the tab is
 * shown again the task runs at once if a period has passed since its last run, so what the operator sees is fresh,
 * and the timer starts again.
 *
 * @returns the function that stops it for good
 */
export function startVisibleInterval(task: () => void, periodMs: number, doc: Document = document): () => void {
  let timer: ReturnType<typeof setInterval> | null = null;
  let lastRun = Date.now();
  const run = () => { lastRun = Date.now(); task(); };
  const start = () => { if (timer === null) timer = setInterval(run, periodMs); };
  const stop = () => { if (timer !== null) { clearInterval(timer); timer = null; } };
  const onVisibility = () => {
    if (doc.visibilityState === 'hidden') {
      stop();
      return;
    }
    if (Date.now() - lastRun >= periodMs) run();
    start();
  };
  if (doc.visibilityState !== 'hidden') start();
  doc.addEventListener('visibilitychange', onVisibility);
  return () => {
    stop();
    doc.removeEventListener('visibilitychange', onVisibility);
  };
}
