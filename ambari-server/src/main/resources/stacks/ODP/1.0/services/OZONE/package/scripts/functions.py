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
