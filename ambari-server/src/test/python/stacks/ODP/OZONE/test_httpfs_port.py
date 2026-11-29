#!/usr/bin/env python3
"""
Licensed to the Apache Software Foundation (ASF) under one
or more contributor license agreements. See the NOTICE file
distributed with this work for additional information
regarding copyright ownership. The ASF licenses this file
to you under the Apache License, Version 2.0 (the
"License"); you may not use this file except in compliance
with the License. You may obtain a copy of the License at

    http://www.apache.org/licenses/LICENSE-2.0

Unless required by applicable law or agreed to in writing, software
distributed under the License is distributed on an "AS IS" BASIS,
WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
See the License for the specific language governing permissions and
limitations under the License.

The port of the Ozone HttpFS gateway: Ozone reads httpfs.http.port from httpfs-site.xml and ignores the
HTTPFS_HTTP_PORT of httpfs-env.sh, so the port set in ozone-httpfs-env must reach httpfs-site.xml.
"""

import importlib.util
from pathlib import Path
import unittest

SCRIPTS = Path(__file__).resolve().parents[5] / "main/resources/stacks/ODP/1.0/services/OZONE/package/scripts"
spec = importlib.util.spec_from_file_location("odp_ozone_functions", SCRIPTS / "functions.py")
functions = importlib.util.module_from_spec(spec)
spec.loader.exec_module(functions)


class TestHttpfsPort(unittest.TestCase):

  def test_the_port_of_ozone_httpfs_env_is_written_to_httpfs_site(self):
    site = {"httpfs.ssl.enabled": "true"}
    result = functions.httpfs_site_with_port(site, 14076)
    self.assertEqual("14076", result["httpfs.http.port"])
    self.assertEqual("true", result["httpfs.ssl.enabled"])
    self.assertNotIn("httpfs.http.port", site)

  def test_a_port_set_in_ozone_httpfs_site_is_kept(self):
    result = functions.httpfs_site_with_port({"httpfs.http.port": "14500"}, 14076)
    self.assertEqual("14500", result["httpfs.http.port"])

  def test_a_blank_site_value_does_not_hide_the_env_port(self):
    result = functions.httpfs_site_with_port({"httpfs.http.port": " "}, "14076")
    self.assertEqual("14076", result["httpfs.http.port"])

  def test_without_any_port_the_gateway_keeps_its_own_default(self):
    self.assertNotIn("httpfs.http.port", functions.httpfs_site_with_port({}, None))


if __name__ == "__main__":
  unittest.main()
