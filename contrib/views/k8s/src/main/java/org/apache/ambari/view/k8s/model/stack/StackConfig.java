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

package org.apache.ambari.view.k8s.model.stack;

import java.util.List;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

@JsonIgnoreProperties(ignoreUnknown = true)
public class StackConfig {
    public String name;          // "superset-env"
    /**
     * What the Secret KDPS writes this configuration to is named after, instead of {@link #name}: the Secret is
     * {@code <release>-<secretSuffix>}. For a configuration whose default name a chart takes for one of its own
     * Secrets: Superset's chart names its env Secret {@code <release>-superset-env} for a release whose name lacks
     * "superset", which Helm then refuses to create over the one KDPS wrote.
     */
    public String secretSuffix;
    public String label;         // optional display label
    public String description;
    public List<StackProperty> properties;

    /**
     * Whether this configuration holds account passwords the operator may choose in the wizard rather than settings of
     * the release: it is never written to the release's configuration Secret. Its properties feed the keys of the
     * service's {@code generatedSecrets} that name them ({@code GeneratedSecret.GeneratedKey#configProperty}).
     */
    public boolean credentials;
}
