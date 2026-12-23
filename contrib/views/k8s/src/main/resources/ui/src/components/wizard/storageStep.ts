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

import { getAtStr } from '../ServiceInstallationModal/bindings';
import { parseQuantity } from '../ServiceInstallationModal/resourceChecks';

/*
 * The volumes a release claims are set at the wizard's Storage step: a top-level group of the service form marked
 * `wizardStep: "storage"` is shown there instead of at the chart step. Its fields are ordinary form fields, so the
 * values a deploy sends do not depend on the step they are typed at.
 */
export const STORAGE_STEP = 'storage';

const isStorageGroup = (f: any): boolean => f?.type === 'group' && f?.wizardStep === STORAGE_STEP;

/** The groups of the form shown at the Storage step, always open there. */
export const storageStepForm = (form: any[] | undefined): any[] =>
  (form || []).filter(isStorageGroup).map((g: any) => ({ ...g, collapsed: false }));

/** The form without the groups shown at the Storage step. */
export const formWithoutStorageStep = (form: any[] | undefined): any[] =>
  (form || []).filter((f: any) => !isStorageGroup(f));

export interface StorageTotals {
  /** Bytes claimed by every install. */
  always: number;
  /** Bytes claimed only with an optional part of the service (fields marked `storageOptional`). */
  optional: number;
  /** Labels of the size fields whose value is not a Kubernetes quantity. */
  unreadable: string[];
}

/** What the size fields of the Storage step (marked `storageSize`) add up to. */
export const storageTotals = (form: any[] | undefined, values: any): StorageTotals => {
  const totals: StorageTotals = { always: 0, optional: 0, unreadable: [] };
  const walk = (fields: any[] | undefined) => (fields || []).forEach((f: any) => {
    if (f?.type === 'group') { walk(f.fields); return; }
    if (!f?.storageSize || !f?.name) return;
    const raw = getAtStr(values, f.name) ?? f.defaultValue;
    const bytes = parseQuantity(typeof raw === 'string' ? raw.trim() : raw);
    if (bytes == null) { totals.unreadable.push(f.label || f.name); return; }
    if (f.storageOptional) totals.optional += bytes; else totals.always += bytes;
  });
  walk(storageStepForm(form));
  return totals;
};

/** A byte count the way a claim is written: whole or one-decimal Gi. */
export const formatStorage = (bytes: number): string => {
  const gi = bytes / 2 ** 30;
  return `${Number.isInteger(gi) ? gi : gi.toFixed(1)}Gi`;
};
