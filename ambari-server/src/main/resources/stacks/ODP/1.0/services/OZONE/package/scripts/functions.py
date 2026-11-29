#!/usr/bin/env python3
"""
Licensed to the Apache Software Foundation (ASF) under one
or more contributor license agreements.  See the NOTICE file
distributed with this work for additional information
regarding copyright ownership.  The ASF licenses this file
to you under the Apache License, Version 2.0 (the
"License"); you may not use this file except in compliance
with the License.  You may obtain a copy of the License at

    http://www.apache.org/licenses/LICENSE-2.0

Unless required by applicable law or agreed to in writing, software
distributed under the License is distributed on an "AS IS" BASIS,
WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
See the License for the specific language governing permissions and
limitations under the License.

"""

import os
import re
import math
import datetime

from resource_management.core.shell import checked_call

def calc_xmn_from_xms(heapsize_str, xmn_percent, xmn_max):
  """
  @param heapsize_str: str (e.g '1000m')
  @param xmn_percent: float (e.g 0.2)
  @param xmn_max: integer (e.g 512)
  """
  heapsize = int(re.search(r'\d+',heapsize_str).group(0))
  heapsize_unit = re.search(r'\D+',heapsize_str).group(0)
  xmn_val = int(math.floor(heapsize*xmn_percent))
  xmn_val -= xmn_val % 8
  
  result_xmn_val = xmn_max if xmn_val > int(xmn_max) else xmn_val
  return str(result_xmn_val) + heapsize_unit

def ensure_unit_for_memory(memory_size):
  memory_size_values = re.findall('\\d+', str(memory_size))
  memory_size_unit = re.findall('\\D+', str(memory_size))

  if len(memory_size_values) > 0:
    unit = 'm'
    if len(memory_size_unit) > 0:
      unit = memory_size_unit[0]
    if unit not in ['b', 'k', 'm', 'g', 't', 'p']:
      raise Exception("Memory size unit error. %s - wrong unit" % unit)
    return "%s%s" % (memory_size_values[0], unit)
  else:
    raise Exception('Memory size can not be calculated')

def httpfs_site_with_port(site_properties, env_port):
  """
  The properties of the HttpFS gateway's httpfs-site.xml. Ozone's gateway takes its port from httpfs.http.port
  in that file (14000 by default) and ignores the HTTPFS_HTTP_PORT that httpfs-env.sh exports, so the port of
  ozone-httpfs-env (httpfs_http_port) is written there, unless ozone-httpfs-site already sets its own.
  """
  properties = dict(site_properties)
  if not str(properties.get('httpfs.http.port') or '').strip() and str(env_port or '').strip():
    properties['httpfs.http.port'] = str(env_port).strip()
  return properties

def httpfs_core_site(core_site, ozone_site, om_hosts):
  """
  The core-site.xml of the HttpFS gateway. Its file system is fs.defaultFS: on a cluster with HDFS the
  core-site rendered for Ozone is HDFS's, whose fs.defaultFS (hdfs://<nameservice>) the gateway cannot
  even resolve, as it has no hdfs-site.xml. The gateway serves Ozone: ofs:// with the Ozone Manager's
  service id, else its address, else its host.
  """
  properties = dict(core_site)
  ids = str(ozone_site.get('ozone.om.internal.service.id') or ozone_site.get('ozone.om.service.ids') or '').strip()
  authority = ids.split(',')[0].strip() if ids else str(ozone_site.get('ozone.om.address') or '').strip()
  if not authority and om_hosts:
    authority = om_hosts[0]
  if authority:
    properties['fs.defaultFS'] = 'ofs://' + authority
  return properties

def core_site_with_ozone_proxyusers(core_site, ozone_core_site, httpfs_hosts):
  """
  The core-site.xml of an Ozone server on a cluster with HDFS: HDFS's core-site, plus the proxy-user rules
  of ozone-core-site (the HttpFS gateway's account acts for people on the Ozone Manager), which HDFS's
  core-site does not carry. A rule value Ambari left as an unresolved ${...} variable is replaced by the
  gateway hosts. On a cluster without HDFS there is no core-site: what was given (the lazy-failing value
  of a missing config type) is returned as it is, never read.
  """
  if not isinstance(core_site, dict) or not isinstance(ozone_core_site, dict):
    return core_site
  properties = dict(core_site)
  for key, value in ozone_core_site.items():
    if not key.startswith('hadoop.proxyuser.') or key in properties:
      continue
    value = str(value)
    if '${' in value:
      if not key.endswith('.hosts') or not httpfs_hosts:
        continue
      value = ','.join(httpfs_hosts)
    properties[key] = value
  return properties

def httpfs_site_with_security(site_properties, security_enabled):
  """
  On a kerberized cluster the HttpFS gateway signs in its callers and itself with Kerberos. Without
  httpfs.authentication.type it uses Hadoop's simple sign-in, where a caller names the user it wants
  (user.name=...) and the gateway acts as that user with its own Kerberos identity. Ambari's Kerberos
  descriptor sets both types, but they do not reach ozone-httpfs-site when Ozone is added to a cluster
  already kerberized, so they are enforced here.
  """
  properties = dict(site_properties)
  if security_enabled:
    properties['httpfs.authentication.type'] = 'kerberos'
    properties['httpfs.hadoop.authentication.type'] = 'kerberos'
  return properties
