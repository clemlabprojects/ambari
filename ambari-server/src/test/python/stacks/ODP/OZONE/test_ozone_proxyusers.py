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

The Ozone servers on a cluster with HDFS render HDFS's core-site: the proxy-user rules of ozone-core-site
(the HttpFS gateway acting for people on the Ozone Manager) must reach it.
"""

import importlib.util
from pathlib import Path
import unittest

from resource_management.libraries.script.config_dictionary import ConfigDictionary, UnknownConfiguration

SCRIPTS = Path(__file__).resolve().parents[5] / "main/resources/stacks/ODP/1.0/services/OZONE/package/scripts"
spec = importlib.util.spec_from_file_location("odp_ozone_functions_proxy", SCRIPTS / "functions.py")
functions = importlib.util.module_from_spec(spec)
spec.loader.exec_module(functions)


class TestOzoneProxyusers(unittest.TestCase):

  def test_the_gateway_rules_are_added_and_the_rest_of_hdfs_core_site_kept(self):
    core = {"fs.defaultFS": "hdfs://prod", "hadoop.proxyuser.hive.hosts": "*"}
    ozone = {"hadoop.proxyuser.ozone.groups": "*", "hadoop.proxyuser.ozone.hosts": "gw1.example.com", "fs.defaultFS": "ofs://om"}
    result = functions.core_site_with_ozone_proxyusers(core, ozone, ["gw1.example.com"])
    self.assertEqual("*", result["hadoop.proxyuser.ozone.groups"])
    self.assertEqual("gw1.example.com", result["hadoop.proxyuser.ozone.hosts"])
    self.assertEqual("hdfs://prod", result["fs.defaultFS"])
    self.assertEqual("*", result["hadoop.proxyuser.hive.hosts"])
    self.assertNotIn("hadoop.proxyuser.ozone.hosts", core)

  def test_an_unresolved_host_variable_becomes_the_gateway_hosts(self):
    ozone = {"hadoop.proxyuser.ozone.hosts": "${clusterHostInfo/ozone_ozone_httpfs_gateway_hosts}"}
    result = functions.core_site_with_ozone_proxyusers({}, ozone, ["gw1", "gw2"])
    self.assertEqual("gw1,gw2", result["hadoop.proxyuser.ozone.hosts"])

  def test_an_unresolved_variable_without_gateway_is_left_out(self):
    ozone = {"hadoop.proxyuser.ozone.hosts": "${clusterHostInfo/ozone_httpfs_gateway_hosts}", "hadoop.proxyuser.x.groups": "${y}"}
    self.assertEqual({}, functions.core_site_with_ozone_proxyusers({}, ozone, []))

  def test_a_cluster_without_hdfs_has_no_core_site_and_does_not_fail(self):
    # what the agent gives params for a config type the cluster does not have: a value that fails when read
    configurations = ConfigDictionary({"ozone-core-site": {"hadoop.proxyuser.ozone.hosts": "gw1"}})
    core_site = configurations["core-site"]
    self.assertIsInstance(core_site, UnknownConfiguration)
    result = functions.core_site_with_ozone_proxyusers(core_site, configurations["ozone-core-site"], ["gw1"])
    self.assertIs(core_site, result)

  def test_the_agent_config_dictionary_is_read_as_a_dict(self):
    configurations = ConfigDictionary({"core-site": {"fs.defaultFS": "hdfs://prod"},
                                       "ozone-core-site": {"hadoop.proxyuser.ozone.groups": "*"}})
    result = functions.core_site_with_ozone_proxyusers(configurations["core-site"], configurations["ozone-core-site"], [])
    self.assertEqual({"fs.defaultFS": "hdfs://prod", "hadoop.proxyuser.ozone.groups": "*"}, result)

  def test_a_rule_hdfs_already_sets_is_kept(self):
    result = functions.core_site_with_ozone_proxyusers({"hadoop.proxyuser.ozone.hosts": "a"}, {"hadoop.proxyuser.ozone.hosts": "b"}, ["b"])
    self.assertEqual("a", result["hadoop.proxyuser.ozone.hosts"])


if __name__ == "__main__":
  unittest.main()
