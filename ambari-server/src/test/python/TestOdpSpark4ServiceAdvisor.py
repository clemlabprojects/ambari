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

import importlib.util
import os
from unittest import TestCase


class TestOdpSpark4ServiceAdvisor(TestCase):

  test_directory = os.path.dirname(os.path.abspath(__file__))
  resources_path = os.path.join(test_directory, '../../main/resources')

  def load(self, name, relative_path):
    path = os.path.join(self.resources_path, relative_path)
    spec = importlib.util.spec_from_file_location(name, path)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module

  def setUp(self):
    # the service advisor of ODP 1.3 loads the base module from the stacks directory
    self.load('ambari_configuration', 'stacks/ambari_configuration.py')
    self.load('stack_advisor', 'stacks/stack_advisor.py')
    self.spark4 = self.load('odp_spark4_service_advisor', 'stacks/ODP/1.3/services/SPARK4/service_advisor.py')

  hosts = {"items": [{"Hosts": {"host_name": "h1"}}, {"Hosts": {"host_name": "h2"}}]}

  def services(self, service_names, spark4_components, configurations=None):
    def component(name, hostnames):
      return {"StackServiceComponents": {"component_name": name, "display_name": name, "cardinality": "0+",
                                         "hostnames": hostnames}}
    services = [{"StackServices": {"service_name": name}, "components": []} for name in service_names]
    services.append({"StackServices": {"service_name": "SPARK4"},
                     "components": [component(name, hostnames) for name, hostnames in spark4_components.items()]})
    return {"services": services,
            "configurations": configurations if configurations is not None else self.spark4_configurations()}

  def spark4_configurations(self, filesystem_type="HDFS"):
    return {
      "cluster-env": {"properties": {"security_enabled": "false"}},
      "core-env": {"properties": {"core_filesystem_type": filesystem_type}},
      "hdfs-site": {"properties": {"dfs.nameservices": "nameservice1"}},
      "capacity-scheduler": {"properties": {"yarn.scheduler.capacity.root.queues": "default"}},
      "spark4-defaults": {"properties": {"spark.history.ui.port": "18083", "spark.yarn.queue": "default",
                                         "spark.sql.warehouse.dir": "/apps/spark/warehouse"}},
      "spark4-env": {"properties": {"spark4_filesystem_type": filesystem_type, "spark.atlas.hook": "false"}},
      "spark4-thrift-sparkconf": {"properties": {"spark.yarn.queue": "default", "spark.master": "yarn",
                                                 "spark.shuffle.service.enabled": "true"}},
      "spark4-atlas-application.properties": {"properties": {"enable.external.atlas.for.spark": "false"}}
    }
  def test_history_server_address_names_the_spark4_ui_port(self):
    advisor = self.spark4.Spark4ServiceAdvisor()
    services = self.services(["CORE", "HDFS", "YARN"],
                             {"SPARK4_JOBHISTORYSERVER": ["h1"], "SPARK4_CLIENT": ["h1", "h2"]})
    configurations = {}

    advisor.getServiceConfigurationRecommendations(configurations, {}, services, self.hosts)

    self.assertEqual("h1:18083", configurations["spark4-defaults"]["properties"]["spark.yarn.historyServer.address"])

  def test_history_server_address_follows_the_ssl_port(self):
    advisor = self.spark4.Spark4ServiceAdvisor()
    configurations = self.spark4_configurations()
    configurations["spark4-defaults"]["properties"]["spark.ssl.enabled"] = "true"
    services = self.services(["CORE", "HDFS", "YARN"],
                             {"SPARK4_JOBHISTORYSERVER": ["h2"], "SPARK4_CLIENT": ["h1", "h2"]}, configurations)
    recommendations = {}

    advisor.getServiceConfigurationRecommendations(recommendations, {}, services, self.hosts)

    self.assertEqual("h2:18483", recommendations["spark4-defaults"]["properties"]["spark.yarn.historyServer.address"])

  def test_thrift_server_keeps_the_shuffle_data_without_yarn(self):
    advisor = self.spark4.Spark4ServiceAdvisor()
    services = self.services(["CORE", "HDFS"],
                             {"SPARK4_JOBHISTORYSERVER": ["h1"], "SPARK4_CLIENT": ["h1"],
                              "SPARK4_THRIFTSERVER": ["h2"]})
    configurations = {}

    advisor.getServiceConfigurationRecommendations(configurations, {}, services, self.hosts)

    thrift = configurations["spark4-thrift-sparkconf"]["properties"]
    self.assertEqual("false", thrift["spark.shuffle.service.enabled"])
    self.assertEqual("true", thrift["spark.dynamicAllocation.shuffleTracking.enabled"])

  def test_thrift_server_keeps_the_shuffle_service_on_yarn(self):
    advisor = self.spark4.Spark4ServiceAdvisor()
    services = self.services(["CORE", "HDFS", "YARN"],
                             {"SPARK4_JOBHISTORYSERVER": ["h1"], "SPARK4_CLIENT": ["h1"],
                              "SPARK4_THRIFTSERVER": ["h2"]})
    configurations = {}

    advisor.getServiceConfigurationRecommendations(configurations, {}, services, self.hosts)

    thrift = configurations.get("spark4-thrift-sparkconf", {}).get("properties", {})
    self.assertNotIn("spark.shuffle.service.enabled", thrift)

  def test_atlas_hook_adds_the_listener_and_the_spark4_conf(self):
    advisor = self.spark4.Spark4ServiceAdvisor()
    services = self.services(["CORE", "HDFS", "YARN", "ATLAS"],
                             {"SPARK4_JOBHISTORYSERVER": ["h1"], "SPARK4_CLIENT": ["h1"]})
    configurations = {}

    advisor.getServiceConfigurationRecommendations(configurations, {}, services, self.hosts)

    defaults = configurations["spark4-defaults"]["properties"]
    self.assertEqual("true", configurations["spark4-env"]["properties"]["spark.atlas.hook"])
    self.assertIn("org.apache.atlas.spark.hook.SparkAtlasQueryExecutionListener",
                  defaults["spark.sql.queryExecutionListeners"])
    self.assertIn("-Datlas.conf=/etc/spark4/conf", defaults["spark.driver.extraJavaOptions"])
    self.assertIn("-Datlas.conf=/etc/spark4/conf", defaults["spark.executor.extraJavaOptions"])

  def test_unknown_yarn_queue_is_reported_for_both_spark4_sites(self):
    advisor = self.spark4.Spark4ServiceAdvisor()
    configurations = self.spark4_configurations()
    configurations["spark4-defaults"]["properties"]["spark.yarn.queue"] = "missing_queue"
    configurations["spark4-thrift-sparkconf"]["properties"]["spark.yarn.queue"] = "missing_queue"
    services = self.services(["CORE", "HDFS", "YARN"],
                             {"SPARK4_JOBHISTORYSERVER": ["h1"], "SPARK4_CLIENT": ["h1"]}, configurations)
    recommended = {"spark4-defaults": {"properties": {"spark.yarn.queue": "default"}},
                   "spark4-thrift-sparkconf": {"properties": {"spark.yarn.queue": "default"}}}

    problems = advisor.getServiceConfigurationsValidationItems(configurations, recommended, services, self.hosts)

    self.assertEqual(["spark.yarn.queue", "spark.yarn.queue"],
                     [problem["config-name"] for problem in problems if problem["config-name"] == "spark.yarn.queue"])
    self.assertEqual({"ERROR"}, {problem["level"] for problem in problems})

  def test_hdfs_selector_falls_back_when_hdfs_is_not_installed(self):
    advisor = self.spark4.Spark4ServiceAdvisor()
    services = self.services(["CORE", "YARN"],
                             {"SPARK4_JOBHISTORYSERVER": ["h1"], "SPARK4_CLIENT": ["h1"]},
                             self.spark4_configurations(filesystem_type="HDFS"))

    problems = advisor.getServiceConfigurationsValidationItems({}, {}, services, self.hosts)

    # the filesystem selector resolves to the preferred filesystem of the cluster, so no warning is raised
    self.assertEqual([], [problem for problem in problems if problem["config-name"] == "spark4_filesystem_type"])

  def test_layout_validation_uses_the_spark4_cardinalities(self):
    advisor = self.spark4.Spark4ServiceAdvisor()
    services = self.services(["CORE", "HDFS", "YARN"], {"SPARK4_CLIENT": ["h1", "h2"]})

    self.assertEqual([], [item for item in advisor.getServiceComponentLayoutValidations(services, self.hosts)
                          if item["level"] == "ERROR"])

