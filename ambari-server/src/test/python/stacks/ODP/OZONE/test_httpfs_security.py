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

On a kerberized cluster the Ozone HttpFS gateway must sign in its callers with Kerberos, never with
Hadoop's simple sign-in (a caller naming any user).
"""

import importlib.util
from pathlib import Path
import unittest

SCRIPTS = Path(__file__).resolve().parents[5] / "main/resources/stacks/ODP/1.0/services/OZONE/package/scripts"
spec = importlib.util.spec_from_file_location("odp_ozone_functions_security", SCRIPTS / "functions.py")
functions = importlib.util.module_from_spec(spec)
spec.loader.exec_module(functions)


class TestHttpfsSecurity(unittest.TestCase):

  def test_a_kerberized_cluster_gets_kerberos_sign_in_on_both_sides(self):
    site = {"httpfs.ssl.enabled": "true"}
    result = functions.httpfs_site_with_security(site, True)
    self.assertEqual("kerberos", result["httpfs.authentication.type"])
    self.assertEqual("kerberos", result["httpfs.hadoop.authentication.type"])
    self.assertEqual("true", result["httpfs.ssl.enabled"])
    self.assertNotIn("httpfs.authentication.type", site)

  def test_a_simple_setting_left_on_a_kerberized_cluster_is_overridden(self):
    result = functions.httpfs_site_with_security({"httpfs.authentication.type": "simple"}, True)
    self.assertEqual("kerberos", result["httpfs.authentication.type"])

  def test_an_unsecured_cluster_is_left_as_it_is(self):
    self.assertEqual({"a": "b"}, functions.httpfs_site_with_security({"a": "b"}, False))


if __name__ == "__main__":
  unittest.main()
