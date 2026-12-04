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

import { startVisibleInterval } from '../visibleInterval';

/**
 * A page left open in a background tab must not go on polling the Ambari server: the timers stop while the tab is
 * hidden and catch up once when it is shown again.
 */
describe('startVisibleInterval', () => {
  let state: 'visible' | 'hidden';
  const listeners: Array<() => void> = [];
  const doc = {
    get visibilityState() { return state; },
    addEventListener: (_: string, l: () => void) => { listeners.push(l); },
    removeEventListener: (_: string, l: () => void) => { const i = listeners.indexOf(l); if (i >= 0) listeners.splice(i, 1); },
  } as unknown as Document;
  const show = (s: 'visible' | 'hidden') => { state = s; listeners.slice().forEach((l) => l()); };

  beforeEach(() => { jest.useFakeTimers(); state = 'visible'; listeners.length = 0; });
  afterEach(() => { jest.useRealTimers(); });

  it('runs the task every period while the page is visible', () => {
    const task = jest.fn();
    const stop = startVisibleInterval(task, 1000, doc);
    jest.advanceTimersByTime(3500);
    expect(task).toHaveBeenCalledTimes(3);
    stop();
  });

  it('does not run while the page is hidden', () => {
    const task = jest.fn();
    const stop = startVisibleInterval(task, 1000, doc);
    jest.advanceTimersByTime(1000);
    show('hidden');
    jest.advanceTimersByTime(60000);
    expect(task).toHaveBeenCalledTimes(1);
    stop();
  });

  it('runs at once when the page is shown again after more than a period, then resumes', () => {
    const task = jest.fn();
    const stop = startVisibleInterval(task, 1000, doc);
    show('hidden');
    jest.advanceTimersByTime(5000);
    show('visible');
    expect(task).toHaveBeenCalledTimes(1);
    jest.advanceTimersByTime(2000);
    expect(task).toHaveBeenCalledTimes(3);
    stop();
  });

  it('does not run twice when the page is hidden and shown within a period', () => {
    const task = jest.fn();
    const stop = startVisibleInterval(task, 1000, doc);
    jest.advanceTimersByTime(400);
    show('hidden');
    show('visible');
    expect(task).not.toHaveBeenCalled();
    jest.advanceTimersByTime(1000);
    expect(task).toHaveBeenCalledTimes(1);
    stop();
  });

  it('starts hidden without running, and stops for good', () => {
    state = 'hidden';
    const task = jest.fn();
    const stop = startVisibleInterval(task, 1000, doc);
    jest.advanceTimersByTime(3000);
    expect(task).not.toHaveBeenCalled();
    stop();
    show('visible');
    jest.advanceTimersByTime(3000);
    expect(task).not.toHaveBeenCalled();
    expect(listeners.length).toBe(0);
  });
});
