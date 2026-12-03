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

/** A form field that names the context capability (or capabilities, all needed) switching it on. */
export interface AutoEnableField {
  name: string;
  autoEnableWhenContext: string | string[];
}

/** What the wizard remembers between two runs of {@link planContextAutoEnable}. Both sets are updated by it. */
export interface AutoEnableMemory {
  /** `<context id>:<field>` of the toggles already switched on for a context: done once, so a toggle the operator
   *  switched off afterwards stays off. */
  applied: Set<string>;
  /** The fields the wizard itself switched on and has not switched off since. */
  switchedOn: Set<string>;
}

/** The fields of a service definition's form, at any depth, that a context capability switches on. */
export function autoEnableFields(form: any[]): AutoEnableField[] {
  const out: AutoEnableField[] = [];
  const collect = (fields: any[]) => {
    for (const f of fields || []) {
      if (f && typeof f === 'object') {
        if (f.autoEnableWhenContext && f.name) out.push(f);
        if (Array.isArray(f.fields)) collect(f.fields);
      }
    }
  };
  collect(form);
  return out;
}

/** Whether the context's resolved fields give a value under the capability (every one of them, for a list). */
export function contextProvides(resolvedFields: Record<string, any>, capability: string | string[]): boolean {
  const one = (cap: string) => Object.keys(resolvedFields || {})
    .some((k) => k.startsWith(cap + '.') && String(resolvedFields[k] ?? '').trim() !== '');
  return Array.isArray(capability) ? capability.length > 0 && capability.every(one) : one(capability);
}

/**
 * The toggles to switch on and off for the selected platform context.
 *
 * <p>A toggle is switched on once per context when the context provides its capability. When the operator then picks
 * a context that does not provide it, a toggle the wizard switched on itself is to be switched off again: left on, it
 * asks for a Hive or Polaris catalog the new context cannot give, and the deploy fails. A toggle the operator
 * switched on is never named, nor one whose value comes from the release being upgraded ({@code keep}).
 *
 * <p>The memory is updated here, so this is called once per change of context, outside any state updater.
 *
 * @param keep fields the wizard must not change
 * @returns the fields to set to true, and those to set to false if they are still true
 */
export function planContextAutoEnable(fields: AutoEnableField[], resolvedFields: Record<string, any>, contextId: string,
                                      memory: AutoEnableMemory,
                                      keep: Set<string> = new Set()): { enable: string[]; disable: string[] } {
  const enable: string[] = [];
  const disable: string[] = [];
  for (const f of fields) {
    if (keep.has(f.name)) continue;
    const key = `${contextId}:${f.name}`;
    if (contextProvides(resolvedFields, f.autoEnableWhenContext)) {
      if (memory.applied.has(key)) continue;
      memory.applied.add(key);
      memory.switchedOn.add(f.name);
      enable.push(f.name);
    } else if (memory.switchedOn.has(f.name)) {
      memory.switchedOn.delete(f.name);
      // Coming back to a context that provides the capability switches the toggle on again.
      for (const k of Array.from(memory.applied)) if (k.endsWith(`:${f.name}`)) memory.applied.delete(k);
      disable.push(f.name);
    }
  }
  return { enable, disable };
}
