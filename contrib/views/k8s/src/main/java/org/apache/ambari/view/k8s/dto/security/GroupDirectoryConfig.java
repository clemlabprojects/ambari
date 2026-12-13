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

package org.apache.ambari.view.k8s.dto.security;

import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * The directory a service reads people's groups from, whatever the sign-in mode of the profile (OIDC included): the
 * optional "Directory for groups" part of a security profile. Empty and not ticked "Same directory as sign-in", nothing
 * reads groups from a directory.
 */
public class GroupDirectoryConfig {
    /**
     * The tick "Same directory as sign-in": the profile's LDAP sign-in directory gives the groups (it needs a bind
     * account, a user base DN and a filter holding {@code {0}}); the part's other fields are then not kept. Off (null)
     * by default: the sign-in directory is never lent without it.
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public Boolean sameAsSignIn;
    /**
     * {@code ldaps://host:port}, or {@code ldap://host:port}: Trino 484 then sends the bind password unencrypted (it
     * does not use StartTLS) and needs {@code ldap.allow-insecure=true}, which KDPS writes.
     */
    public String url;
    public String bindDn;
    public String bindPassword;
    /** Where the people are, e.g. {@code cn=users,cn=accounts,dc=example,dc=com}. */
    public String userBaseDn;
    /** e.g. {@code (uid={0})}: {@code {0}} is the person's user name. */
    public String userSearchFilter;
    /** The attribute that names a group, {@code cn} when empty. */
    public String groupNameAttribute;
    /**
     * On a read of the profiles, whether a bind password is stored: the password itself is never sent back (see
     * {@code SecurityProfileService#loadMaskedProfiles}). Never stored with the profile.
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public Boolean bindPasswordSet;
}
