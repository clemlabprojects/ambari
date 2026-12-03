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

/** A Kubernetes Service a discovery field lists: its first port, and every named port as `name:port,name:port`. */
export interface DiscoveredService {
  value?: string;
  port?: string | number;
  namedPorts?: string;
}

/**
 * The port a discovery field fills in for the Service the operator picked: the port named {@code preferPortName}
 * when the field asks for one and the Service has it, else the Service's first port.
 *
 * <p>A Trino deployed with TLS serves HTTP on 8080 and HTTPS on 8443, in that order. Superset speaks HTTPS to it in
 * every authenticated mode, so its picker prefers the port named https; a Trino without TLS has no such port and
 * keeps 8080.
 */
export function pickServicePort(service: DiscoveredService | undefined, preferPortName?: string): number | undefined {
  if (!service) return undefined;
  if (preferPortName) {
    for (const entry of String(service.namedPorts || '').split(',')) {
      const [name, port] = entry.split(':');
      if (name === preferPortName && port && !Number.isNaN(Number(port))) return Number(port);
    }
  }
  return service.port == null || service.port === '' || Number.isNaN(Number(service.port))
    ? undefined : Number(service.port);
}
