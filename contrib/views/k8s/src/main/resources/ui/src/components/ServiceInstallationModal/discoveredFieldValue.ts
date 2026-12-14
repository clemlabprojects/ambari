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
 * A value built from a Service a `k8s-discovery` field found: `{host}` (its in-cluster name,
 * `<service>.<namespace>.svc.cluster.local`), `{port}`, `{service}` and `{namespace}` are replaced. Null when the template
 * needs the port and the Service has none, or when the host is not a Service name and the template needs its parts.
 */
export function discoveredFieldValue(template: string, host: string, port?: string | number | null): string | null {
  const parts = host.split('.');
  const service = parts.length >= 2 ? parts[0] : null;
  const namespace = parts.length >= 2 ? parts[1] : null;
  if (template.includes('{port}') && (port == null || String(port) === '')) return null;
  if ((template.includes('{service}') || template.includes('{namespace}')) && (!service || !namespace)) return null;
  return template
    .split('{host}').join(host)
    .split('{port}').join(port == null ? '' : String(port))
    .split('{service}').join(service || '')
    .split('{namespace}').join(namespace || '');
}
