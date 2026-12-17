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

import com.fasterxml.jackson.annotation.JsonAlias;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

@JsonIgnoreProperties(ignoreUnknown = true)
public class StackProperty {
    public String name;
    public String displayName;
    public String description;

    // Types: "string", "int", "boolean", "password", "content"
    public String type = "string";

    @JsonAlias("default")
    public Object value;

    // If set, the service reads the content of this file from classpath relative to config
    public String valueSourceFile;

    public boolean required = false;
    public String language;

    /** Regular expression a password must match (the service's password rule); the wizard and the deploy check it. */
    public String pattern;

    /** What the operator is told when the value does not match {@link #pattern}. */
    public String patternMessage;

    /** Placeholder of the field in the wizard, e.g. what leaving it empty does. */
    public String placeholder;
}