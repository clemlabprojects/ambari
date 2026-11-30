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
import re

OPTIONS_LINE = "options='{{hue_db_options}}'"
KINIT_PATH_LINE = "kinit_path={{kinit_path_local}}"


def with_database_options(template):
  """The hue.ini template with the database options (hue_db_options) in its [[database]] section.
  Templates referencing hue_db_options already render them; a [[database]] section already holding
  an options= line is left alone (configobj refuses duplicate keys)."""
  if "hue_db_options" in template:
    return template
  section = re.search(r"\[\[database\]\](.*?)(?=\n[ \t]*\[|\Z)", template, re.S)
  if section is None or re.search(r"^[ \t]*options[ \t]*=", section.group(1), re.M):
    return template
  return template[:section.end(1)] + "\n" + OPTIONS_LINE + template[section.end(1):]


def with_kinit_path(template):
  """The hue.ini template with kinit_path in its [[kerberos]] section. Without it Hue runs a bare 'kinit',
  which its configuration check reports as a path that does not exist. A template already setting
  kinit_path, or without a [[kerberos]] section, is left alone."""
  section = re.search(r"\[\[kerberos\]\](.*?)(?=\n[ \t]*(?:\[|\{%[ \t]*endif)|\Z)", template, re.S)
  if section is None or re.search(r"^[ \t]*kinit_path[ \t]*=", section.group(1), re.M):
    return template
  return template[:section.end(1)] + "\n" + KINIT_PATH_LINE + template[section.end(1):]


# Hue's own default for [proxy] whitelist, which old templates repeated (Hadoop 1 ports)
DEFAULT_PROXY_SECTION = r"^\[proxy\][ \t]*\r?\n[ \t]*whitelist[ \t]*=[ \t]*\(localhost\|127\\\.0\\\.0\\\.1\):\(50030\|50070\|50060\|50075\)[ \t]*\r?\n"
# [shell] and everything under it, up to the next top-level section or template block
SHELL_SECTION = r"^\[shell\][ \t]*\r?\n.*?(?=^[ \t]*(?:\[(?!\[)|\{%)|\Z)"


def without_obsolete_sections(template):
  """The hue.ini template without the sections Hue 4 ignores: [shell] (the shell app no longer exists) and a
  [proxy] section that only repeats Hue's default whitelist. A [proxy] whitelist changed by hand is kept."""
  template = re.sub(SHELL_SECTION, "", template, flags=re.S | re.M)
  return re.sub(DEFAULT_PROXY_SECTION, "", template, flags=re.M)


# Links the first templates named for the HDFS and MapReduce homes; odp-select only creates the -client ones
CLIENT_HOMES = ((r"^([ \t]*hadoop_hdfs_home[ \t]*=[ \t]*/usr/odp/current/hadoop-hdfs)/?[ \t]*$", r"\1-client"),
                (r"^([ \t]*hadoop_mapred_home[ \t]*=[ \t]*/usr/odp/current/hadoop-mapreduce)/?[ \t]*$", r"\1-client"))


def with_client_homes(template):
  """The hue.ini template with hadoop_hdfs_home and hadoop_mapred_home on the hadoop-hdfs-client and
  hadoop-mapreduce-client links, instead of hadoop-hdfs and hadoop-mapreduce, which do not exist."""
  for find, replace in CLIENT_HOMES:
    template = re.sub(find, replace, template, flags=re.M)
  return template
