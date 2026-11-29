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

The file system of the Ozone HttpFS gateway: on a cluster with HDFS, the core-site rendered for Ozone is
HDFS's (fs.defaultFS = hdfs://<nameservice>); the gateway must use Ozone (ofs://).
"""

import importlib.util
from pathlib import Path
import unittest

SCRIPTS = Path(__file__).resolve().parents[5] / "main/resources/stacks/ODP/1.0/services/OZONE/package/scripts"
spec = importlib.util.spec_from_file_location("odp_ozone_functions_core", SCRIPTS / "functions.py")
functions = importlib.util.module_from_spec(spec)
spec.loader.exec_module(functions)

HDFS_CORE_SITE = {"fs.defaultFS": "hdfs://prod", "hadoop.security.authentication": "kerberos"}


class TestHttpfsCoreSite(unittest.TestCase):

  def test_the_om_service_id_names_the_file_system_and_the_rest_is_kept(self):
    result = functions.httpfs_core_site(HDFS_CORE_SITE, {"ozone.om.service.ids": "omservice"}, ["om1.example.com"])
    self.assertEqual("ofs://omservice", result["fs.defaultFS"])
    self.assertEqual("kerberos", result["hadoop.security.authentication"])
    self.assertEqual("hdfs://prod", HDFS_CORE_SITE["fs.defaultFS"])

  def test_the_internal_service_id_wins_over_the_list_of_ids(self):
    site = {"ozone.om.internal.service.id": "om-local", "ozone.om.service.ids": "om-remote,om-local"}
    self.assertEqual("ofs://om-local", functions.httpfs_core_site({}, site, [])["fs.defaultFS"])

  def test_several_ids_without_an_internal_one_give_the_first(self):
    self.assertEqual("ofs://a", functions.httpfs_core_site({}, {"ozone.om.service.ids": "a, b"}, [])["fs.defaultFS"])

  def test_without_service_id_the_om_address_then_its_host(self):
    self.assertEqual("ofs://om1:9862", functions.httpfs_core_site({}, {"ozone.om.address": "om1:9862"}, ["om2"])["fs.defaultFS"])
    self.assertEqual("ofs://om2", functions.httpfs_core_site({}, {}, ["om2"])["fs.defaultFS"])

  def test_nothing_known_keeps_the_given_file_system(self):
    self.assertEqual("hdfs://prod", functions.httpfs_core_site(HDFS_CORE_SITE, {}, [])["fs.defaultFS"])


if __name__ == "__main__":
  unittest.main()
