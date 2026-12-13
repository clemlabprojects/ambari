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

// Save (Global Security page) or Next (wizard) clicked with a field in error: the first field in error is brought into
// view and focused, and the Global Security page names the fields in error in one short line beside its Save button.

/** A field in error, as the line names it. */
export interface FieldInError {
  label: string;
  reason: string;
}

/**
 * The reason in a few words: the field's message up to its first ", ", ": " or ". " (an ldap:// address is not cut),
 * without its trailing full stop and with a small first letter. "Must contain {0}, the user name, ..." gives
 * "must contain {0}".
 */
export function shortReason(message: unknown): string {
  const text = String(message ?? '').trim();
  const cut = text.search(/(, |: |\. )/);
  const head = (cut >= 0 ? text.slice(0, cut) : text).replace(/\.$/, '').trim();
  return head ? head.charAt(0).toLowerCase() + head.slice(1) : head;
}

/**
 * One short line naming the fields in error with their reason, the first `shown` ones and "and N more"; undefined
 * when none is in error.
 */
export function fieldsInErrorLine(fields: FieldInError[], shown = 3): string | undefined {
  if (!fields.length) return undefined;
  const named = fields.slice(0, shown).map((f) => `${f.label}: ${shortReason(f.reason)}`).join('; ');
  return fields.length > shown ? `${named}; and ${fields.length - shown} more` : named;
}

const FOCUSABLE = 'input:not([type="hidden"]):not([disabled]), textarea:not([disabled]), select:not([disabled]),'
  + ' button:not([disabled]), [tabindex]:not([tabindex="-1"])';

/**
 * Brings the first field shown in error under `root` (an antd form item marked as an error) into view and puts the
 * focus in it. The page may not have drawn the error yet when it is called (right after a validation that failed): it
 * then looks again on the next frames, a few times, and does nothing when no field turns red.
 */
export function focusFirstFieldInError(root: ParentNode | null | undefined, attempts = 10): void {
  const item = root?.querySelector?.('.ant-form-item-has-error');
  if (!item) {
    if (attempts > 0) setTimeout(() => focusFirstFieldInError(root, attempts - 1), 30);
    return;
  }
  (item as HTMLElement).scrollIntoView?.({ block: 'center', behavior: 'smooth' });
  item.querySelector<HTMLElement>(FOCUSABLE)?.focus({ preventScroll: true });
}
