#!/usr/bin/env python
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
import json
import os
import re

from resource_management.core.logger import Logger
from resource_management.libraries.functions.default import default
from resource_management.libraries.functions import stack_select
from resource_management.libraries.functions import conf_select
from resource_management.libraries.functions.constants import StackFeature
from resource_management.libraries.functions.format import format
from resource_management.libraries.functions.get_bare_principal import get_bare_principal
from resource_management.libraries.functions.get_kinit_path import get_kinit_path
from resource_management.libraries.functions.is_empty import is_empty
from resource_management.libraries.functions.setup_ranger_plugin_xml import generate_ranger_service_config
from resource_management.libraries.script.script import Script
from resource_management.libraries.functions.stack_features import check_stack_feature, get_stack_feature_version


def _to_bool(value, default=False):
  if value is None:
    return default
  return str(value).strip().lower() in ("true", "yes", "1", "on")


def _to_int(value, default):
  try:
    return int(str(value).strip())
  except Exception:
    return default


def _resolve_ambari_template_value(raw_value, replacements):
  if raw_value is None:
    return ""
  value = str(raw_value)
  for key, replacement in replacements.items():
    value = value.replace("{{" + key + "}}", str(replacement))
  return value.strip()


config = Script.get_config()
stack_root = Script.get_stack_root()

# Command/stack execution context from Ambari.
version = default("/commandParams/version", None)
version_for_stack_feature_checks = get_stack_feature_version(config)
retry_enabled = default("/commandParams/command_retry_enabled", False)

# Core runtime identities and Java prerequisites used by all Polaris components.
polaris_user = config['configurations']['polaris-env']['polaris_user']
user_group = config['configurations']['cluster-env']['user_group']
java64_home = config['ambariLevelParams']['java_home']
# Polaris requires Java 21 on ODP 1.3.2.0+; the metainfo javaHomeSelector points us at the secondary JDK.
# Ambari 2.8.x routes the selector through host/command/ambariLevel params depending on the dispatch
# path, and the selected home itself may sit in hostLevelParams or ambariLevelParams: resolve from any
# of them (as HIVE does). polaris_java_home always exists for template rendering and falls back to
# java64_home on stacks without secondary_java_home_support.
host_level_params = default("/hostLevelParams", {})
ambari_level_params = default("/ambariLevelParams", {})
command_params_map = default("/commandParams", {})
java_home_selector = (
  host_level_params.get("java_home_selector")
  or command_params_map.get("java_home_selector")
  or ambari_level_params.get("java_home_selector")
  or "java_home"
)
stack_supports_secondary_java_home = check_stack_feature(
  StackFeature.SECONDARY_JAVA_HOME_SUPPORT, version_for_stack_feature_checks
)
polaris_java_home = java64_home
if stack_supports_secondary_java_home:
  polaris_java_home = (host_level_params.get(java_home_selector)
                       or ambari_level_params.get(java_home_selector)
                       or java64_home)
jdk_location = default("/ambariLevelParams/jdk_location", "/usr/share/java")
custom_postgres_jdbc_name = default("/ambariLevelParams/custom_postgres_jdbc_name", None)

# Cluster-level security context used to decide kerberos-aware execution paths.
security_enabled = str(default("/configurations/cluster-env/security_enabled", "false")).lower() == "true"
kinit_path_local = get_kinit_path(default("/configurations/kerberos-env/executable_search_paths", None))

# Polaris filesystem/layout parameters consumed by scripts during configure/start.
polaris_log_dir = default("/configurations/polaris-env/polaris_log_dir", "/var/log/polaris")
polaris_pid_dir = default("/configurations/polaris-env/polaris_pid_dir", "/var/run/polaris")
polaris_pid_file = format("{polaris_pid_dir}/polaris.pid")
polaris_conf_dir = default("/configurations/polaris-env/polaris_conf_dir", "/etc/polaris/conf")
polaris_conf_file = default("/configurations/polaris-env/polaris_conf_file", "application.properties")
polaris_data_dir = default("/configurations/polaris-env/polaris_data_dir", "/var/lib/polaris")
polaris_keytab_path = default("/configurations/polaris-env/polaris_keytab", "/etc/security/keytabs/polaris.service.keytab")
polaris_principal_value = default("/configurations/polaris-env/polaris_principal", "polaris/_HOST@EXAMPLE.COM")
polaris_jaas_conf = default("/configurations/polaris-env/polaris_jaas_file", format("{polaris_conf_dir}/polaris_jaas.conf"))
polaris_jaas_context = default("/configurations/polaris-env/polaris_jaas_context", "PolarisServer")

polaris_home = default("/configurations/polaris-env/polaris_home",
                      format("{stack_root}/current/polaris-server"))
polaris_tools_home = default("/configurations/polaris-env/polaris_tools_home",
                            format("{stack_root}/current/polaris-tools"))
polaris_mcp_home = default("/configurations/polaris-env/polaris_mcp_home", polaris_tools_home)
polaris_console_home = default("/configurations/polaris-env/polaris_console_home", polaris_tools_home)

# User-facing Polaris service parameters (bootstrap principals, OIDC toggles, TLS).
# These are kept in params.py so both configure-time templating and runtime actions
# use the same normalized values.
polaris_env_content = config['configurations']['polaris-env']['content']
# A service installed before the logging configuration existed still gets the Ranger categories:
# without them a plugin that cannot deliver audits fails silently. WARN, not INFO — the Iceberg
# catalog is busy and the per-request chatter is not worth the disk.
polaris_logging_properties_content = default(
  "/configurations/polaris-logging-properties/content",
  "# Additional Quarkus logging categories for Polaris.\n"
  "quarkus.log.category.\"org.apache.ranger\".level=WARN\n"
  "quarkus.log.category.\"org.apache.ranger.audit\".level=WARN\n"
  "quarkus.log.category.\"org.apache.polaris.extension.auth.ranger\".level=WARN\n"
)
polaris_opts = config['configurations']['polaris-env']['polaris_opts']
polaris_admin_username = config['configurations']['polaris-env']['polaris_admin_username']
polaris_admin_password = config['configurations']['polaris-env']['polaris_admin_password']
polaris_admin_password_escaped = str(polaris_admin_password or "").replace("'", "'\"'\"'")
polaris_bootstrap_realms_raw = default("/configurations/polaris-env/polaris_bootstrap_realms", "POLARIS").strip()
# Comma-separated list of principal names to ensure exist in Polaris on every start and on
# the SYNC_PRINCIPALS custom command. Operator-declared (not pulled from IdP) so the IdP
# stays the source of truth for credentials but Polaris doesn't grow user state implicitly.
polaris_managed_principals_raw = str(default("/configurations/polaris-env/polaris_managed_principals", "")).strip()
polaris_managed_principals = [n.strip() for n in polaris_managed_principals_raw.split(",") if n.strip()]
polaris_oidc_use_cluster_config = _to_bool(default("/configurations/polaris-env/polaris_oidc_use_cluster_config", "true"), True)
polaris_oidc_override_auth_server_url = str(default("/configurations/polaris-env/polaris_oidc_override_auth_server_url", "")).strip()
polaris_oidc_override_client_id = str(default("/configurations/polaris-env/polaris_oidc_override_client_id", "")).strip()
polaris_oidc_override_client_secret = str(default("/configurations/polaris-env/polaris_oidc_override_client_secret", "")).strip()
polaris_console_oidc_client_id = str(default("/configurations/polaris-env/polaris_console_oidc_client_id", "")).strip()
polaris_ozone_principal_secret = str(default("/configurations/polaris-env/polaris_ozone_principal_secret", ""))
polaris_ozone_catalog_name = str(default("/configurations/polaris-env/polaris_ozone_catalog_name", "ozone")).strip() or "ozone"
polaris_ozone_catalog_base_location = str(default("/configurations/polaris-env/polaris_ozone_catalog_base_location", "s3://ozone/polaris/")).strip()
polaris_ozone_catalog_allowed_locations_raw = str(default("/configurations/polaris-env/polaris_ozone_catalog_allowed_locations", "s3://ozone/")).strip()
polaris_ozone_s3_endpoint = str(default("/configurations/polaris-env/polaris_ozone_s3_endpoint", "")).strip()
polaris_ozone_s3_region = str(default("/configurations/polaris-env/polaris_ozone_s3_region", "us-east-1")).strip() or "us-east-1"
polaris_ozone_s3_path_style_access = _to_bool(default("/configurations/polaris-env/polaris_ozone_s3_path_style_access", "true"), True)
polaris_ssl_enabled = _to_bool(default("/configurations/polaris-env/polaris_ssl_enabled", "false"), False)
# TLS material is the operator's: the keystore, truststore and PEM paths and the passwords come from the
# configuration only (no default store, no default password). The service advisor requires them when TLS
# is enabled.
polaris_ssl_keystore_password = str(default("/configurations/polaris-env/polaris_ssl_keystore_password", ""))
polaris_ssl_truststore_password = str(default("/configurations/polaris-env/polaris_ssl_truststore_password", ""))
polaris_ssl_key_password = str(default("/configurations/polaris-env/polaris_ssl_key_password", ""))
polaris_ssl_keystore_password_escaped = polaris_ssl_keystore_password.replace("'", "'\"'\"'")
polaris_ssl_truststore_password_escaped = polaris_ssl_truststore_password.replace("'", "'\"'\"'")
polaris_ssl_key_password_escaped = polaris_ssl_key_password.replace("'", "'\"'\"'")
# MCP server (Python/uvicorn) and Console (nginx) cannot read JKS, so they take PEMs.
polaris_mcp_tls_enabled = _to_bool(default("/configurations/polaris-env/polaris_mcp_tls_enabled", "false"), False)
polaris_mcp_tls_cert_file = str(default("/configurations/polaris-env/polaris_mcp_tls_cert_file", "")).strip()
polaris_mcp_tls_key_file = str(default("/configurations/polaris-env/polaris_mcp_tls_key_file", "")).strip()
polaris_mcp_tls_ca_file = str(default("/configurations/polaris-env/polaris_mcp_tls_ca_file", "")).strip()
polaris_console_tls_enabled = _to_bool(default("/configurations/polaris-env/polaris_console_tls_enabled", "false"), False)
polaris_console_tls_cert_file = str(default("/configurations/polaris-env/polaris_console_tls_cert_file", "")).strip()
polaris_console_tls_key_file = str(default("/configurations/polaris-env/polaris_console_tls_key_file", "")).strip()
polaris_jaas_conf_template = config['configurations']['polaris-jaas-conf']['content']

polaris_start_command = default("/configurations/polaris-env/polaris_start_command", "").strip()
polaris_stop_command = default("/configurations/polaris-env/polaris_stop_command", "").strip()

# Backward-compatible command normalization. Older stack definitions referenced
# `bin/polaris` but service control must run `bin/server`.
if not polaris_start_command:
  polaris_start_command = format("{polaris_home}/bin/server")
else:
  # Backward compatibility: older stacks used bin/polaris as start command.
  # bin/polaris is now the CLI wrapper; service runtime must use bin/server.
  start_parts = polaris_start_command.split()
  if len(start_parts) > 0 and start_parts[0].endswith("/bin/polaris"):
    start_parts[0] = start_parts[0][:-len("/bin/polaris")] + "/bin/server"
    polaris_start_command = " ".join(start_parts)
if not polaris_stop_command:
  polaris_stop_command = None
else:
  stop_parts = polaris_stop_command.split()
  if len(stop_parts) > 0 and stop_parts[0].endswith("/bin/polaris"):
    stop_parts[0] = stop_parts[0][:-len("/bin/polaris")] + "/bin/server"
    polaris_stop_command = " ".join(stop_parts)

# Load mutable config dictionaries once; all later derived values are written
# back into these maps before files are rendered by configure().
application_properties = dict(config['configurations']['polaris-application-properties'])
polaris_db_properties = dict(config['configurations']['polaris-db-properties'])
cluster_name = config.get('clusterName', "cluster")

# Backward compatibility: this key was used in older Polaris auth wiring but in
# current Polaris it is interpreted as a realm type and breaks config parsing.
for legacy_auth_key in (
  "polaris.authentication.active-roles-provider.type",
  "polaris.active-roles-provider.type",
):
  if legacy_auth_key in application_properties:
    del application_properties[legacy_auth_key]

oidc_admin_url = str(default("/configurations/oidc-env/oidc_admin_url", "")).strip()
oidc_realm = str(default("/configurations/oidc-env/oidc_realm", "")).strip()
oidc_available = oidc_admin_url != "" and oidc_realm != ""

# Normalize legacy Quarkus keys so operators can upgrade configs without
# startup failures from renamed options.
# Normalize deprecated Quarkus logging keys to current *.enabled variants.
if "quarkus.log.console.enable" in application_properties:
  if "quarkus.log.console.enabled" not in application_properties:
    application_properties["quarkus.log.console.enabled"] = application_properties["quarkus.log.console.enable"]
  del application_properties["quarkus.log.console.enable"]
if "quarkus.log.file.enable" in application_properties:
  if "quarkus.log.file.enabled" not in application_properties:
    application_properties["quarkus.log.file.enabled"] = application_properties["quarkus.log.file.enable"]
  del application_properties["quarkus.log.file.enable"]

if "quarkus.log.console.enabled" not in application_properties:
  application_properties["quarkus.log.console.enabled"] = "false"
if "quarkus.log.file.enabled" not in application_properties:
  application_properties["quarkus.log.file.enabled"] = "true"

# Polaris TLS settings are modeled in polaris-env; map to Quarkus TLS properties.
if polaris_ssl_enabled:
  if not str(application_properties.get("quarkus.http.ssl-port", "")).strip():
    application_properties["quarkus.http.ssl-port"] = "8443"

  insecure_requests = str(application_properties.get("quarkus.http.insecure-requests", "")).strip().lower()
  if insecure_requests not in ("enabled", "redirect", "disabled"):
    application_properties["quarkus.http.insecure-requests"] = "redirect"

  if not str(application_properties.get("quarkus.http.ssl.certificate.key-store-file-type", "")).strip():
    application_properties["quarkus.http.ssl.certificate.key-store-file-type"] = "JKS"
  if not str(application_properties.get("quarkus.http.ssl.certificate.trust-store-file-type", "")).strip():
    application_properties["quarkus.http.ssl.certificate.trust-store-file-type"] = "JKS"

  # an empty alias means "the only key entry": do not hand Quarkus a blank value
  if not str(application_properties.get("quarkus.http.ssl.certificate.key-store-key-alias", "")).strip():
    application_properties.pop("quarkus.http.ssl.certificate.key-store-key-alias", None)
  application_properties["quarkus.http.ssl.certificate.key-store-password"] = "${POLARIS_SSL_KEYSTORE_PASSWORD}"
  # without a key password Quarkus uses the keystore password (clusters set up before the property existed)
  if polaris_ssl_key_password:
    application_properties["quarkus.http.ssl.certificate.key-store-key-password"] = "${POLARIS_SSL_KEY_PASSWORD}"
  if str(application_properties.get("quarkus.http.ssl.certificate.trust-store-file", "")).strip():
    application_properties["quarkus.http.ssl.certificate.trust-store-password"] = "${POLARIS_SSL_TRUSTSTORE_PASSWORD}"
else:
  # TLS is disabled: remove SSL-only keys so Quarkus does not try to load
  # keystore/truststore material.
  for tls_key in (
    "quarkus.http.ssl.certificate.key-store-file",
    "quarkus.http.ssl.certificate.key-store-file-type",
    "quarkus.http.ssl.certificate.key-store-key-alias",
    "quarkus.http.ssl.certificate.key-store-password",
    "quarkus.http.ssl.certificate.key-store-key-password",
    "quarkus.http.ssl.certificate.trust-store-file",
    "quarkus.http.ssl.certificate.trust-store-file-type",
    "quarkus.http.ssl.certificate.trust-store-password",
  ):
    if tls_key in application_properties:
      del application_properties[tls_key]

  # Quarkus refuses the key without TLS ("Cannot set quarkus.http.insecure-requests without enabling SSL"),
  # whatever its value: plain HTTP is all it serves then.
  application_properties.pop("quarkus.http.insecure-requests", None)

polaris_auth_type = str(application_properties.get("polaris.authentication.type", "internal")).strip().lower()
if polaris_auth_type not in ("internal", "external", "mixed"):
  polaris_auth_type = "internal"

# Persist normalized auth mode into generated application.properties.
application_properties["polaris.authentication.type"] = polaris_auth_type

# External credentials need an external identity provider and an external authorizer:
# Polaris refuses to start otherwise.
polaris_credential_mode = str(application_properties.get("polaris.authentication.credential-mode", "internal")).strip().lower()
polaris_authorization_type = str(application_properties.get("polaris.authorization.type", "internal")).strip().lower()
if polaris_credential_mode == "external" and (polaris_auth_type == "internal" or polaris_authorization_type == "internal"):
  Logger.warning(
    "polaris.authentication.credential-mode=external needs OIDC authentication and the Ranger authorizer "
    "(authentication={0}, authorization={1}); using internal.".format(polaris_auth_type, polaris_authorization_type)
  )
  polaris_credential_mode = "internal"
if polaris_credential_mode not in ("internal", "external"):
  polaris_credential_mode = "internal"
application_properties["polaris.authentication.credential-mode"] = polaris_credential_mode
if polaris_credential_mode == "external":
  # external principals are named by the token only: Polaris warns about an id claim
  application_properties.pop("polaris.oidc.principal-mapper.id-claim-path", None)
else:
  # Internal credentials activate only the token roles named PRINCIPAL_ROLE:<role>; any other mapped role is
  # ignored and the signed-in user gets none. Enabling OIDC writes the external form ($1, a role name for Ranger).
  polaris_role_replacement_key = "polaris.oidc.principal-roles-mapper.mappings[0].replacement"
  polaris_role_replacement = str(application_properties.get(polaris_role_replacement_key, "") or "").strip()
  if polaris_role_replacement and not polaris_role_replacement.startswith("PRINCIPAL_ROLE:"):
    application_properties[polaris_role_replacement_key] = "PRINCIPAL_ROLE:" + polaris_role_replacement

# Hive Metastore federation: Iceberg's HiveCatalog in Polaris reads the metastore client settings
# from hive-site.xml on the Polaris classpath (the conf dir), written when federation is enabled
# and the cluster has a Hive Metastore. HIVE connections only support IMPLICIT authentication:
# Polaris talks to the metastore as its own (Kerberos) identity.
HIVE_METASTORE_CLIENT_KEYS = [
  "hive.metastore.uris",
  "hive.metastore.sasl.enabled",
  "hive.metastore.kerberos.principal",
  "hive.metastore.client.socket.timeout",
]
# Ambari Web cannot load a property name containing double quotes, so the stack defines features as
# polaris.features.<NAME>; application.properties needs the quoted form polaris.features."<NAME>",
# the one of Polaris' bundled defaults (both forms together fail the configuration validation).
FEDERATION_FEATURE = 'polaris.features."ENABLE_CATALOG_FEDERATION"'
CONNECTION_TYPES_FEATURE = 'polaris.features."SUPPORTED_CATALOG_CONNECTION_TYPES"'
AUTHENTICATION_TYPES_FEATURE = 'polaris.features."SUPPORTED_EXTERNAL_CATALOG_AUTHENTICATION_TYPES"'

for _key in [k for k in application_properties if re.match(r'^polaris\.features\.[A-Z0-9_]+$', k)]:
  application_properties.setdefault('polaris.features."{0}"'.format(_key.split('.')[-1]), application_properties[_key])
  del application_properties[_key]


def _add_feature_list_value(properties, key, default_values, value):
  """Adds value to a JSON list feature, starting from default_values when it is not set."""
  try:
    values = json.loads(properties.get(key) or "null") or list(default_values)
  except ValueError:
    Logger.warning("{0} is not a JSON list; setting it to its default plus {1}.".format(key, value))
    values = list(default_values)
  if value not in values:
    values.append(value)
  properties[key] = json.dumps(values, separators=(",", ":"))


hive_metastore_hosts = default("/clusterHostInfo/hive_metastore_hosts", [])
polaris_federation_enabled = str(application_properties.get(FEDERATION_FEATURE, "false")).strip().lower() == "true"
polaris_hive_federation = polaris_federation_enabled and len(hive_metastore_hosts) > 0
polaris_hive_site = {}
if polaris_hive_federation:
  hive_site = default("/configurations/hive-site", {})
  polaris_hive_site = {k: hive_site[k] for k in HIVE_METASTORE_CLIENT_KEYS if k in hive_site}
  _add_feature_list_value(application_properties, CONNECTION_TYPES_FEATURE, ["ICEBERG_REST"], "HIVE")
  # not Polaris' default list: with federation enabled, Polaris refuses to start when a listed type
  # has no credential vendor (GCP has none in ODP)
  _add_feature_list_value(application_properties, AUTHENTICATION_TYPES_FEATURE, ["OAUTH"], "IMPLICIT")
  if security_enabled and polaris_authorization_type != "ranger":
    # the Ranger authorizer logs the Polaris JVM in with its keytab; nothing else does
    Logger.warning("Hive federation on a Kerberized cluster needs polaris.authorization.type=ranger: "
                   "the metastore connection uses the Kerberos login of the Ranger authorizer.")

# OIDC is mapped from cluster-level oidc-env when enabled, with explicit
# override knobs preserved for custom/external IdP topologies.
if polaris_auth_type in ("external", "mixed"):
  application_properties["quarkus.oidc.tenant-enabled"] = "true"
  if not str(application_properties.get("quarkus.oidc.application-type", "")).strip():
    application_properties["quarkus.oidc.application-type"] = "service"

  if polaris_oidc_use_cluster_config and oidc_available:
    application_properties["quarkus.oidc.auth-server-url"] = "{0}/realms/{1}".format(
      oidc_admin_url.rstrip('/'),
      oidc_realm
    )
    application_properties["quarkus.oidc.client-id"] = "{0}-polaris".format(cluster_name)
  else:
    if polaris_oidc_override_auth_server_url:
      application_properties["quarkus.oidc.auth-server-url"] = polaris_oidc_override_auth_server_url
    if polaris_oidc_override_client_id:
      application_properties["quarkus.oidc.client-id"] = polaris_oidc_override_client_id
    if polaris_oidc_override_client_secret:
      application_properties["quarkus.oidc.credentials.secret"] = polaris_oidc_override_client_secret
else:
  application_properties["quarkus.oidc.tenant-enabled"] = "false"

# Build deterministic bootstrap realm list and credentials payload consumed by
# polaris.py metastore bootstrap/admin operations.
bootstrap_realms_source = default("/configurations/polaris-env/polaris_bootstrap_realms", "POLARIS").strip()
if not bootstrap_realms_source:
  bootstrap_realms_source = application_properties.get("polaris.realm-context.realms", "POLARIS").strip()
bootstrap_realms = [r.strip() for r in bootstrap_realms_source.split(',') if r.strip()]
polaris_bootstrap_credentials = ""
if polaris_auth_type in ("internal", "mixed") and bootstrap_realms:
  entries = []
  for realm in bootstrap_realms:
    entries.append("{0},{1},{2}".format(realm, polaris_admin_username, polaris_admin_password))
  polaris_bootstrap_credentials = ";".join(entries)
polaris_bootstrap_credentials_escaped = polaris_bootstrap_credentials.replace("'", "'\"'\"'")

# RDBMS bootstrap inputs for relational-jdbc persistence mode.
polaris_db_flavor = str(default("/configurations/polaris-db-properties/DB_FLAVOR", "POSTGRES")).upper()
polaris_create_db_dbuser = str(default("/configurations/polaris-db-properties/create_db_dbuser", "true")).lower() == "true"
polaris_db_host = str(default("/configurations/polaris-db-properties/db_host", "localhost")).strip() or "localhost"
polaris_db_port = int(default("/configurations/polaris-db-properties/db_port", 5432))
if ":" in polaris_db_host and polaris_db_host.count(":") == 1:
  host_part, port_part = polaris_db_host.rsplit(":", 1)
  if port_part.isdigit():
    polaris_db_host = host_part
    polaris_db_port = int(port_part)
polaris_db_name = str(default("/configurations/polaris-db-properties/db_name", "polaris")).strip() or "polaris"
polaris_db_user = str(default("/configurations/polaris-db-properties/db_user", "polaris")).strip() or "polaris"
polaris_db_password = default("/configurations/polaris-db-properties/db_password", "")
polaris_db_root_user = str(default("/configurations/polaris-db-properties/db_root_user", "postgres")).strip() or "postgres"
polaris_db_root_password = default("/configurations/polaris-db-properties/db_root_password", "")
polaris_privelege_user_jdbc_url = str(default("/configurations/polaris-db-properties/polaris_privelege_user_jdbc_url",
                                              format("jdbc:postgresql://{polaris_db_host}:{polaris_db_port}/postgres"))).strip()

# Keep datasource runtime settings aligned with polaris-db-properties so agent-side
# config generation does not depend on UI recommendation payload completeness.
persistence_type = str(application_properties.get("polaris.persistence.type", "in-memory")).strip().lower()
if persistence_type == "relational-jdbc":
  db_host_port = "{0}:{1}".format(polaris_db_host, polaris_db_port)
  application_properties["quarkus.datasource.db-kind"] = "postgresql"
  application_properties["quarkus.datasource.jdbc.driver"] = "org.postgresql.Driver"
  application_properties["quarkus.datasource.jdbc.url"] = "jdbc:postgresql://{0}/{1}".format(
    db_host_port, polaris_db_name
  )
  application_properties["quarkus.datasource.username"] = polaris_db_user
  if str(polaris_db_password).strip():
    application_properties["quarkus.datasource.password"] = polaris_db_password

# Resolve effective service protocol/port from requested mode plus TLS state.
polaris_protocol_requested = str(default("/configurations/polaris-env/polaris_protocol", "http")).strip().lower()
if polaris_protocol_requested not in ("http", "https"):
  polaris_protocol_requested = "http"

if polaris_ssl_enabled:
  polaris_protocol = "https"
else:
  # Keep runtime coherent: HTTPS protocol requires TLS to be enabled.
  polaris_protocol = "http" if polaris_protocol_requested == "https" else polaris_protocol_requested

polaris_http_port = _to_int(default("/configurations/polaris-application-properties/quarkus.http.port", 8181), 8181)
polaris_https_port = _to_int(default("/configurations/polaris-application-properties/quarkus.http.ssl-port", 8443), 8443)
polaris_port = polaris_https_port if polaris_protocol == "https" else polaris_http_port
# Quarkus management interface (health, metrics) is on a separate port when quarkus.management.enabled=true
polaris_management_port = _to_int(default("/configurations/polaris-application-properties/quarkus.management.port", 8182), 8182)
# The management interface serves plain HTTP, whatever polaris_protocol is, unless TLS is configured for it
# (quarkus.management.ssl.* or a named TLS configuration, which Ambari never sets itself).
polaris_management_protocol = "https" if any(
  key.startswith("quarkus.management.ssl.") or key == "quarkus.management.tls-configuration-name"
  for key in application_properties) else "http"

polaris_hosts = sorted(default("/clusterHostInfo/polaris_server_hosts", []))
polaris_service_host = polaris_hosts[0] if polaris_hosts else config['agentLevelParams']['hostname']
polaris_hostname = config['agentLevelParams']['hostname']
polaris_service_url = "{0}://{1}:{2}".format(polaris_protocol, polaris_service_host, polaris_port)

# Ozone topology discovery and integration toggles used by Polaris Ozone
# bootstrap logic (secret retrieval, ACL mode, default catalog endpoint).
ozone_manager_hosts = sorted(default("/clusterHostInfo/ozone_manager_hosts", []))
ozone_s3g_hosts = sorted(default("/clusterHostInfo/ozone_s3_gateway_hosts", []))
ozone_site = config.get('configurations', {}).get('ozone-site', {})
has_ozone_service = len(ozone_manager_hosts) > 0 or "ozone.s3g.http-address" in ozone_site or "ozone.s3g.https-address" in ozone_site
ozone_cmd = format("{stack_root}/current/ozone-client/bin/ozone")
ozone_user = str(default("/configurations/ozone-env/ozone_user", polaris_user)).strip() or polaris_user
ozone_user_keytab = str(default("/configurations/ozone-env/ozone_user_keytab", "")).strip()
ozone_principal_name = str(default("/configurations/ozone-env/ozone_principal_name", "")).strip()
if "_HOST" in ozone_principal_name:
  ozone_principal_name = ozone_principal_name.replace("_HOST", polaris_hostname.lower())
kinit_path_local = get_kinit_path(default("/configurations/kerberos-env/executable_search_paths", None))
ozone_om_service_id = str(default("/configurations/ozone-site/ozone.om.internal.service.id", "")).strip()
if not ozone_om_service_id:
  ozone_om_service_ids = str(default("/configurations/ozone-site/ozone.om.service.ids", "")).strip()
  if ozone_om_service_ids:
    ozone_om_service_id = ozone_om_service_ids.split(",")[0].strip()

ozone_security_enabled = str(default("/configurations/ozone-site/ozone.security.enabled", "false")).strip().lower() == "true"
ozone_acl_enabled = str(default("/configurations/ozone-site/ozone.acl.enabled", "false")).strip().lower() == "true"
ozone_acl_authorizer = str(default("/configurations/ozone-site/ozone.acl.authorizer.class", "")).strip()
ozone_ranger_plugin_enabled = str(default("/configurations/ranger-ozone-plugin-properties/ranger-ozone-plugin-enabled", "No")).strip().lower() == "yes"
ozone_acl_managed_by_ranger = "ranger" in ozone_acl_authorizer.lower() or ozone_ranger_plugin_enabled

# Autodetect S3 gateway endpoint when operators leave explicit endpoint empty.
if has_ozone_service and not polaris_ozone_s3_endpoint:
  ozone_s3g_https_address = str(default("/configurations/ozone-site/ozone.s3g.https-address", "")).strip()
  ozone_s3g_http_address = str(default("/configurations/ozone-site/ozone.s3g.http-address", "")).strip()
  ozone_s3g_https_port = str(default("/configurations/ozone-site/ozone.s3g.https-port", "9879")).strip() or "9879"
  ozone_s3g_http_port = str(default("/configurations/ozone-site/ozone.s3g.http-port", "9878")).strip() or "9878"

  # the S3 Gateway serves HTTPS only when Ozone's HTTP policy asks for it (HTTP_ONLY by default); its
  # https-address is set either way
  ozone_http_policy = str(default("/configurations/ozone-site/ozone.http.policy", "HTTP_ONLY")).strip().upper()
  endpoint_candidate = ""
  if ozone_s3g_https_address and ozone_http_policy in ("HTTPS_ONLY", "HTTP_AND_HTTPS"):
    endpoint_candidate = "https://{0}:{1}".format(ozone_s3g_https_address.split(":", 1)[0], ozone_s3g_https_port)
  elif ozone_s3g_http_address:
    endpoint_candidate = "http://{0}:{1}".format(ozone_s3g_http_address.split(":", 1)[0], ozone_s3g_http_port)
  elif ozone_s3g_hosts:
    endpoint_candidate = "http://{0}:{1}".format(ozone_s3g_hosts[0], ozone_s3g_http_port)

  if endpoint_candidate:
    endpoint_host = endpoint_candidate.split("://", 1)[1].split(":", 1)[0]
    if endpoint_host in ("0.0.0.0", "::", "localhost", "") and ozone_s3g_hosts:
      endpoint_protocol = endpoint_candidate.split("://", 1)[0]
      endpoint_port = endpoint_candidate.rsplit(":", 1)[1]
      endpoint_candidate = "{0}://{1}:{2}".format(endpoint_protocol, ozone_s3g_hosts[0], endpoint_port)
    polaris_ozone_s3_endpoint = endpoint_candidate

if has_ozone_service and not polaris_ozone_catalog_base_location:
  polaris_ozone_catalog_base_location = "s3://{0}/polaris/".format(cluster_name.lower())
if has_ozone_service and not polaris_ozone_catalog_allowed_locations_raw:
  polaris_ozone_catalog_allowed_locations_raw = "s3://{0}/".format(cluster_name.lower())

# Normalize allowed locations to a deterministic list/string representation.
polaris_ozone_catalog_allowed_locations_list = [
  location.strip()
  for location in polaris_ozone_catalog_allowed_locations_raw.split(",")
  if location and location.strip()
]
polaris_ozone_catalog_allowed_locations = ",".join(polaris_ozone_catalog_allowed_locations_list)

polaris_ssl_keystore_file = str(application_properties.get("quarkus.http.ssl.certificate.key-store-file", "")).strip()
polaris_ssl_keystore_file_type = str(application_properties.get("quarkus.http.ssl.certificate.key-store-file-type", "JKS")).strip() or "JKS"
polaris_ssl_truststore_file = str(application_properties.get("quarkus.http.ssl.certificate.trust-store-file", "")).strip()
polaris_ssl_truststore_file_type = str(application_properties.get("quarkus.http.ssl.certificate.trust-store-file-type", "JKS")).strip() or "JKS"

# MCP/Console launcher parameters are derived here so start scripts stay simple
# and do not replicate option assembly in multiple component scripts.
polaris_mcp_transport = default("/configurations/polaris-env/polaris_mcp_transport", "http")
polaris_mcp_host = default("/configurations/polaris-env/polaris_mcp_host", "0.0.0.0")
polaris_mcp_port = int(default("/configurations/polaris-env/polaris_mcp_port", 8000))
polaris_mcp_protocol_requested = str(default("/configurations/polaris-env/polaris_mcp_protocol", "http")).strip().lower()
if polaris_mcp_protocol_requested not in ("http", "https"):
  polaris_mcp_protocol_requested = "http"
polaris_mcp_protocol = "https" if polaris_mcp_tls_enabled else (
  "http" if polaris_mcp_protocol_requested == "https" else polaris_mcp_protocol_requested
)
polaris_mcp_pid_file = format("{polaris_pid_dir}/polaris-mcp.pid")
# Ambari-managed MCP config file, with no Polaris credentials: every tool call carries the caller's own
# token, so Polaris authenticates and authorizes the caller rather than a service identity.
polaris_mcp_config_file = format("{polaris_conf_dir}/polaris-mcp.env")

polaris_mcp_base_url = default("/configurations/polaris-env/polaris_mcp_base_url", "").strip()
if not polaris_mcp_base_url:
  polaris_mcp_base_url = "{0}/".format(polaris_service_url.rstrip('/'))

polaris_mcp_start_command = default("/configurations/polaris-env/polaris_mcp_start_command", "").strip()
if not polaris_mcp_start_command:
  polaris_mcp_start_command = format(
    "{polaris_mcp_home}/bin/polaris-mcp --transport {polaris_mcp_transport} "
    "--host {polaris_mcp_host} --port {polaris_mcp_port}"
  )
  if polaris_mcp_tls_enabled:
    tls_parts = ["--tls-enabled"]
    if polaris_mcp_tls_cert_file:
      tls_parts.extend(["--tls-cert-file", polaris_mcp_tls_cert_file])
    if polaris_mcp_tls_key_file:
      tls_parts.extend(["--tls-key-file", polaris_mcp_tls_key_file])
    if polaris_mcp_tls_ca_file:
      tls_parts.extend(["--tls-ca-file", polaris_mcp_tls_ca_file])
    polaris_mcp_start_command = "{0} {1}".format(
      polaris_mcp_start_command,
      " ".join(tls_parts)
    )
polaris_mcp_stop_command = default("/configurations/polaris-env/polaris_mcp_stop_command", "").strip()
if not polaris_mcp_stop_command:
  polaris_mcp_stop_command = None

polaris_mcp_hosts = sorted(default("/clusterHostInfo/polaris_mcp_server_hosts", []))

polaris_console_host = default("/configurations/polaris-env/polaris_console_host", "0.0.0.0")
polaris_console_protocol_requested = str(default("/configurations/polaris-env/polaris_console_protocol", "http")).strip().lower()
if polaris_console_protocol_requested not in ("http", "https"):
  polaris_console_protocol_requested = "http"
polaris_console_protocol = "https" if polaris_console_tls_enabled else (
  "http" if polaris_console_protocol_requested == "https" else polaris_console_protocol_requested
)
polaris_console_port = int(default("/configurations/polaris-env/polaris_console_port", 8282))
polaris_console_pid_file = format("{polaris_pid_dir}/polaris-console.pid")

polaris_console_nginx_conf = format("{polaris_conf_dir}/nginx-console.conf")
# nginx bundled in the Polaris tools package (ODP 1.3.2.0 and later), run with its own prefix and configuration.
# Older Polaris tools packages depend on the distribution nginx: use it when no bundled one is installed.
polaris_console_nginx_home = format("{polaris_console_home}/nginx")
if os.path.isfile(os.path.join(polaris_console_nginx_home, "sbin", "nginx")):
  polaris_console_nginx_bin = os.path.join(polaris_console_nginx_home, "sbin", "nginx")
  polaris_console_nginx_mime_types = os.path.join(polaris_console_nginx_home, "conf", "mime.types")
else:
  polaris_console_nginx_bin = "nginx"
  polaris_console_nginx_mime_types = "/etc/nginx/mime.types"
polaris_console_nginx_prefix = format("{polaris_pid_dir}/")

polaris_console_start_command = default("/configurations/polaris-env/polaris_console_start_command", "").strip()
if not polaris_console_start_command:
  polaris_console_start_command = None
polaris_console_stop_command = default("/configurations/polaris-env/polaris_console_stop_command", "").strip()
if not polaris_console_stop_command:
  polaris_console_stop_command = None

polaris_console_hosts = sorted(default("/clusterHostInfo/polaris_console_hosts", []))

# Polaris Console performs direct browser calls to Polaris REST API, so CORS must
# be enabled server-side for the console origin.
console_origin_host = polaris_console_hosts[0] if polaris_console_hosts else polaris_hostname
if not console_origin_host or console_origin_host in ("0.0.0.0", "::", "localhost"):
  console_origin_host = polaris_hostname
console_origin = "{0}://{1}:{2}".format(
  polaris_console_protocol,
  console_origin_host,
  polaris_console_port
)

if "quarkus.http.cors.enabled" not in application_properties:
  application_properties["quarkus.http.cors.enabled"] = "true"
if not str(application_properties.get("quarkus.http.cors.origins", "")).strip():
  application_properties["quarkus.http.cors.origins"] = console_origin
if not str(application_properties.get("quarkus.http.cors.methods", "")).strip():
  application_properties["quarkus.http.cors.methods"] = "GET,POST,PUT,DELETE,PATCH,OPTIONS"
if not str(application_properties.get("quarkus.http.cors.headers", "")).strip():
  application_properties["quarkus.http.cors.headers"] = "Content-Type,Authorization,Polaris-Realm,X-Request-ID"
if not str(application_properties.get("quarkus.http.cors.exposed-headers", "")).strip():
  application_properties["quarkus.http.cors.exposed-headers"] = "*"
if "quarkus.http.cors.access-control-allow-credentials" not in application_properties:
  application_properties["quarkus.http.cors.access-control-allow-credentials"] = "true"
if not str(application_properties.get("quarkus.http.cors.access-control-max-age", "")).strip():
  application_properties["quarkus.http.cors.access-control-max-age"] = "PT10M"

# Kerberos-specific JVM/JAAS parameters are prepared once here and reused by
# configure/start actions to avoid drift.
polaris_jaas_principal = None
polaris_bare_principal = None
polaris_kerberos_opts = ""
if security_enabled:
  current_host = config['agentLevelParams']['hostname'].lower()
  polaris_jaas_principal = polaris_principal_value.replace('_HOST', current_host)
  polaris_bare_principal = get_bare_principal(polaris_principal_value)
  polaris_kerberos_opts = format(
    "-Djava.security.auth.login.config={polaris_jaas_conf} -Djavax.security.auth.useSubjectCredsOnly=false -Dsolr.httpclient.builder.factory=org.apache.solr.client.solrj.impl.Krb5HttpClientBuilder"
  )

# Ozone S3 access id of the polaris principal, for the Ozone-backed (no-STS) Polaris catalog.
# 'ozone s3 getsecret' names the S3 access id after the Kerberos principal; the secret is
# polaris_ozone_principal_secret, which the start-time bootstrap enforces on Ozone (setsecret) and
# writes into the catalog properties, and which polaris_server.py hands to the server JVM as
# AWS_ACCESS_KEY_ID / AWS_SECRET_ACCESS_KEY: with stsUnavailable=true Polaris vends NO credentials
# and its own FileIO (table metadata writes on commit) resolves them through the AWS SDK default
# chain, which is otherwise empty ("Unable to load credentials from any of the providers").
polaris_ozone_s3_access_id = ""
if has_ozone_service and polaris_ozone_s3_endpoint and polaris_ozone_principal_secret:
  polaris_ozone_s3_access_id = polaris_jaas_principal if (security_enabled and polaris_jaas_principal) else polaris_user

# Ranger plugin integration expands Ambari templates, computes repository
# metadata, and injects plugin-specific runtime keys for Polaris.
ranger_policy_configs = []
stack_supports_ranger_kerberos = check_stack_feature(StackFeature.RANGER_KERBEROS_SUPPORT, version_for_stack_feature_checks)
xml_configurations_supported = check_stack_feature(StackFeature.RANGER_XML_CONFIGURATION, version_for_stack_feature_checks)
ranger_admin_hosts = default("/clusterHostInfo/ranger_admin_hosts", [])
has_ranger_admin = len(ranger_admin_hosts) > 0
enable_ranger_polaris = default("/configurations/ranger-polaris-plugin-properties/ranger-polaris-plugin-enabled", "No")
enable_ranger_polaris = str(enable_ranger_polaris).lower() == "yes"

namenode_hosts = default("/clusterHostInfo/namenode_hosts", [])
has_namenode = not len(namenode_hosts) == 0
hadoop_bin_dir = stack_select.get_hadoop_dir("bin") if has_namenode else None
hadoop_conf_dir = conf_select.get_hadoop_conf_dir() if has_namenode else "/etc/hadoop/conf"

enable_ranger_polaris = default("/configurations/polaris-application-properties/polaris.authorization.type", "internal").strip().lower() == "ranger"
if enable_ranger_polaris:
    # get ranger policy url
    policymgr_mgr_url = config['configurations']['admin-properties']['policymgr_external_url']
    if xml_configurations_supported:
      policymgr_mgr_url = config['configurations']['ranger-polaris-security']['ranger.plugin.polaris.policy.rest.url']

    if not is_empty(policymgr_mgr_url) and policymgr_mgr_url.endswith('/'):
      policymgr_mgr_url = policymgr_mgr_url.rstrip('/')

    # ranger audit db user
    xa_audit_db_user = default('/configurations/admin-properties/audit_db_user', 'rangerlogger')

    # ranger polaris service/repository name
    repo_name = str(config['clusterName']) + '_polaris'
    repo_name_value = config['configurations']['ranger-polaris-security']['ranger.plugin.polaris.service.name']
    if not is_empty(repo_name_value) and repo_name_value != "{{repo_name}}":
      repo_name = repo_name_value

    common_name_for_certificate = config['configurations']['ranger-polaris-plugin-properties']['common.name.for.certificate']
    repo_config_username = config['configurations']['ranger-polaris-plugin-properties']['REPOSITORY_CONFIG_USERNAME']
    ranger_plugin_properties = config['configurations']['ranger-polaris-plugin-properties']
    policy_user = config['configurations']['ranger-polaris-plugin-properties']['policy_user']
    repo_config_password = config['configurations']['ranger-polaris-plugin-properties']['REPOSITORY_CONFIG_PASSWORD']

    # ranger-env config
    ranger_env = config['configurations']['ranger-env']

    # create ranger-env config having external ranger credential properties
    if not has_ranger_admin and enable_ranger_polaris:
      external_admin_username = default('/configurations/ranger-polaris-plugin-properties/external_admin_username', 'admin')
      external_admin_password = default('/configurations/ranger-polaris-plugin-properties/external_admin_password', 'admin')
      external_ranger_admin_username = default('/configurations/ranger-polaris-plugin-properties/external_ranger_admin_username', 'amb_ranger_admin')
      external_ranger_admin_password = default('/configurations/ranger-polaris-plugin-properties/external_ranger_admin_password', 'amb_ranger_admin')
      ranger_env = {}
      ranger_env['admin_username'] = external_admin_username
      ranger_env['admin_password'] = external_admin_password
      ranger_env['ranger_admin_username'] = external_ranger_admin_username
      ranger_env['ranger_admin_password'] = external_ranger_admin_password
      ranger_admin_username = external_admin_username
      ranger_admin_password = external_admin_password

    if has_ranger_admin:
      ranger_admin_username = config['configurations']['ranger-env']['admin_username']
      ranger_admin_password = config['configurations']['ranger-env']['admin_password']
is_ranger_kms_ssl_enabled = default("configurations/ranger-kms-site/ranger.service.https.attrib.ssl.enabled", False)

# Defaults for Ranger setup arguments that are optional for Polaris
previous_jdbc_jar = None
downloaded_custom_connector = None
driver_curl_source = None
driver_curl_target = None

if enable_ranger_polaris:
  repo_name = "{0}_polaris".format(config['clusterName'])
  repo_name_value = config['configurations']['ranger-polaris-security']['ranger.plugin.polaris.service.name']
  if not is_empty(repo_name_value) and repo_name_value != "{{repo_name}}":
    repo_name = repo_name_value

  # Bootstrap admin (superuser) policies.
  #
  # The Ranger 'polaris' service definition is hierarchical and NON-recursive: every resource level
  # (root > catalog > {namespace,catalog-role}, namespace > {table,policy}, root > {principal,
  # principal-role}) is a valid leaf and none are mandatory. Consequently a policy scoped to
  # {root:*} authorises only root-level operations (creating/listing top-level collections);
  # operations targeting a specific entity (drop/manage a given catalog, principal, namespace,
  # table, policy, ...) are evaluated against the FULL leaf path and are NOT covered by a root-only
  # policy. To make the Polaris bootstrap admin a true superuser -- this is the identity Ambari
  # itself uses to create catalogs and bootstrap Polaris -- we grant it every access type at every
  # leaf path, mirroring the multiple "all - <resource>" default policies other Ranger services
  # ship. Access types are enumerated statically (no runtime service-def lookup by design); extend
  # POLARIS_RANGER_ACCESS_TYPES if a future Ranger 'polaris' service-def adds access types.
  POLARIS_RANGER_ACCESS_TYPES = [
    "service-access-manage",
    "catalog-create", "catalog-drop", "catalog-list", "catalog-access-manage",
    "catalog-content-manage", "catalog-grants-list", "catalog-grants-manage",
    "catalog-metadata-full", "catalog-metadata-manage", "catalog-policy-attach",
    "catalog-policy-detach", "catalog-properties-read", "catalog-properties-write",
    "catalog-role-create", "catalog-role-drop", "catalog-role-list", "catalog-role-usage",
    "catalog-role-grants-for-grantee-manage", "catalog-role-grants-list",
    "catalog-role-grants-manage", "catalog-role-metadata-full", "catalog-role-properties-read",
    "catalog-role-properties-write",
    "namespace-create", "namespace-drop", "namespace-list", "namespace-grants-list",
    "namespace-grants-manage", "namespace-metadata-full", "namespace-policy-attach",
    "namespace-policy-detach", "namespace-properties-read", "namespace-properties-write",
    "policy-create", "policy-drop", "policy-list", "policy-read", "policy-write",
    "policy-attach", "policy-detach", "policy-grants-manage", "policy-metadata-full",
    "principal-create", "principal-drop", "principal-list", "principal-credentials-reset",
    "principal-credentials-rotate", "principal-grants-list", "principal-grants-manage",
    "principal-grants-for-grantee-manage", "principal-metadata-full",
    "principal-properties-read", "principal-properties-write",
    "principal-role-create", "principal-role-drop", "principal-role-list",
    "principal-role-usage", "principal-role-grants-list", "principal-role-grants-manage",
    "principal-role-grants-for-grantee-manage", "principal-role-metadata-full",
    "principal-role-properties-read", "principal-role-properties-write",
    "table-create", "table-drop", "table-list", "table-data-read", "table-data-write",
    "table-grants-list", "table-grants-manage", "table-metadata-full", "table-policy-attach",
    "table-policy-detach", "table-properties-read", "table-properties-write",
    "table-properties-set", "table-properties-remove", "table-uuid-assign",
    "table-format-version-upgrade", "table-schema-add", "table-schema-set-current",
    "table-partition-spec-add", "table-partition-specs-remove", "table-sort-order-add",
    "table-sort-order-set-default", "table-snapshot-add", "table-snapshots-remove",
    "table-snapshot-ref-set", "table-snapshot-ref-remove", "table-location-set",
    "table-statistics-set", "table-statistics-remove", "table-structure-manage",
    "view-create", "view-drop", "view-list", "view-grants-list", "view-grants-manage",
    "view-metadata-full", "view-properties-read", "view-properties-write",
  ]

  # (policy-name suffix, resource leaf path) -- one policy per valid leaf in the resource hierarchy.
  POLARIS_ADMIN_RESOURCE_PATHS = [
    ("", {"root": ["*"]}),
    ("catalog", {"root": ["*"], "catalog": ["*"]}),
    ("principal", {"root": ["*"], "principal": ["*"]}),
    ("principal-role", {"root": ["*"], "principal-role": ["*"]}),
    ("catalog-role", {"root": ["*"], "catalog": ["*"], "catalog-role": ["*"]}),
    ("namespace", {"root": ["*"], "catalog": ["*"], "namespace": ["*"]}),
    ("table", {"root": ["*"], "catalog": ["*"], "namespace": ["*"], "table": ["*"]}),
    ("policy", {"root": ["*"], "catalog": ["*"], "namespace": ["*"], "policy": ["*"]}),
  ]

  _polaris_admin_accesses = [{"type": at, "isAllowed": "true"} for at in POLARIS_RANGER_ACCESS_TYPES]
  ranger_policy_configs = []
  for _suffix, _resource_values in POLARIS_ADMIN_RESOURCE_PATHS:
    _policy_name = "[AMBARI] - Polaris Admin Access"
    if _suffix:
      _policy_name = "{0} - {1}".format(_policy_name, _suffix)
    ranger_policy_configs.append({
      "isEnabled": "true",
      "service": repo_name,
      "name": _policy_name,
      "resources": {
        _rk: {"values": _rv, "isExcludes": "false", "isRecursive": "false"}
        for _rk, _rv in _resource_values.items()
      },
      "policyItems": [{
        "accesses": [dict(_a) for _a in _polaris_admin_accesses],
        "users": [polaris_admin_username],
        "groups": [],
        "roles": [],
        "conditions": [],
        "delegateAdmin": "true"
      }]
    })

  ssl_keystore_password = config['configurations']['ranger-polaris-policymgr-ssl']['xasecure.policymgr.clientssl.keystore.password']
  ssl_truststore_password = config['configurations']['ranger-polaris-policymgr-ssl']['xasecure.policymgr.clientssl.truststore.password']
  credential_file = format('/etc/ranger/{repo_name}/cred.jceks')
  xa_audit_hdfs_is_enabled = default('/configurations/ranger-polaris-audit/xasecure.audit.destination.hdfs', False)

  policymgr_mgr_url = config['configurations']['ranger-polaris-security']['ranger.plugin.polaris.policy.rest.url']
  if is_empty(policymgr_mgr_url) or policymgr_mgr_url == "{{policymgr_mgr_url}}":
    policymgr_mgr_url = default('/configurations/admin-properties/policymgr_external_url', None)
    if is_empty(policymgr_mgr_url):
      policymgr_mgr_url = default('/configurations/ranger-admin-site/ranger.service.http.url', None)
  if not is_empty(policymgr_mgr_url) and policymgr_mgr_url.endswith('/'):
    policymgr_mgr_url = policymgr_mgr_url.rstrip('/')

  ranger_env = config['configurations']['ranger-env']
  if not has_ranger_admin:
    external_admin_username = default('/configurations/ranger-polaris-plugin-properties/external_admin_username', 'admin')
    external_admin_password = default('/configurations/ranger-polaris-plugin-properties/external_admin_password', 'admin')
    external_ranger_admin_username = default('/configurations/ranger-polaris-plugin-properties/external_ranger_admin_username', 'amb_ranger_admin')
    external_ranger_admin_password = default('/configurations/ranger-polaris-plugin-properties/external_ranger_admin_password', 'amb_ranger_admin')
    ranger_env = {
      'admin_username': external_admin_username,
      'admin_password': external_admin_password,
      'ranger_admin_username': external_ranger_admin_username,
      'ranger_admin_password': external_ranger_admin_password,
    }
    ranger_admin_username = external_ranger_admin_username
    ranger_admin_password = external_admin_password
  else:
    ranger_admin_username = config['configurations']['ranger-env']['admin_username']
    ranger_admin_password = config['configurations']['ranger-env']['admin_password']

  ranger_plugin_properties = config['configurations']['ranger-polaris-plugin-properties']
  ranger_polaris_audit = dict(config['configurations']['ranger-polaris-audit'])
  ranger_polaris_audit_attrs = config['configurationAttributes']['ranger-polaris-audit']
  ranger_polaris_security = config['configurations']['ranger-polaris-security']
  ranger_polaris_security_attrs = config['configurationAttributes']['ranger-polaris-security']
  ranger_polaris_policymgr_ssl = config['configurations']['ranger-polaris-policymgr-ssl']
  ranger_polaris_policymgr_ssl_attrs = config['configurationAttributes']['ranger-polaris-policymgr-ssl']

  policy_user = ranger_plugin_properties['policy_user']
  polaris_service_url_override = default('/configurations/ranger-polaris-plugin-properties/polaris.service.url', '').strip()
  polaris_repository_url = polaris_service_url_override if polaris_service_url_override else polaris_service_url
  # Ranger service-config expects a single realm value for Polaris-Realm header.
  # Resolve it from Polaris realm-context config (first realm if multiple are configured).
  polaris_repository_realm = str(
    application_properties.get('polaris.realm-context.default-realm', '')
  ).strip()
  if is_empty(polaris_repository_realm):
    realms_source = str(application_properties.get('polaris.realm-context.realms', 'POLARIS')).strip()
    if not is_empty(realms_source):
      polaris_repository_realm = realms_source.split(',')[0].strip()
  if is_empty(polaris_repository_realm):
    polaris_repository_realm = 'POLARIS'

  polaris_repository_configuration = {
    'username': ranger_plugin_properties['REPOSITORY_CONFIG_USERNAME'],
    'password': ranger_plugin_properties['REPOSITORY_CONFIG_PASSWORD'],
    # Ranger Polaris service definition requires this field name.
    'polaris.base.url': polaris_repository_url,
    'polaris.realm': polaris_repository_realm,
    # Keep legacy alias for compatibility with older service-def variants.
    'polaris.rest.address': polaris_repository_url,
    'commonNameForCertificate': ranger_plugin_properties['common.name.for.certificate'],
    'ambari.service.check.user': policy_user,
    # Set with or without Kerberos: the repository is only created once, and Kerberos may be
    # enabled later; Ranger then only lets these users download the policies.
    'policy.download.auth.users': polaris_user,
    'tag.download.auth.users': polaris_user,
  }

  custom_ranger_service_config = generate_ranger_service_config(ranger_plugin_properties)
  if len(custom_ranger_service_config) > 0:
    polaris_repository_configuration.update(custom_ranger_service_config)

  polaris_ranger_plugin_repo = {
    'isEnabled': 'true',
    'configs': polaris_repository_configuration,
    'description': 'polaris repo',
    'name': repo_name,
    'type': 'polaris',
  }

  # Keep Ranger runtime keys available when the plugin is enabled, without
  # forcing the selected Polaris authorization backend.
  ranger_template_values = {
    "repo_name": repo_name,
    "policymgr_mgr_url": policymgr_mgr_url or "",
    "credential_file": credential_file,
    "cluster_name": cluster_name,
  }
  ranger_service_name = _resolve_ambari_template_value(
    ranger_polaris_security.get("ranger.plugin.polaris.service.name", ""),
    ranger_template_values,
  )
  if not ranger_service_name or "{{" in ranger_service_name or "}}" in ranger_service_name:
    ranger_service_name = repo_name
  # ---- Upstream-native Ranger contract (Polaris 1.5.0 + Ranger authz-embedded 2.8.0) ----
  # The native authorizer (org.apache.polaris.extension.auth.ranger.RangerPolarisAuthorizerConfig)
  # forwards every polaris.authorization.ranger.<K> to the embedded Ranger plugin as ranger.<K>
  # (or verbatim when <K> starts with 'xasecure.'). serviceName is mandatory; the service NAME is
  # bound to the hard-coded 'polaris' service TYPE via the ranger.authz.* layer, after which
  # RangerAdminRESTClient downloads that service's policies from Ranger Admin. This REPLACES the
  # former custom-extension keys (app-id / kerberos.* / config-files[] / policy-source-impl / plugin.*).
  authz_prefix = "polaris.authorization.ranger"
  application_properties[authz_prefix + ".service-name"] = ranger_service_name
  application_properties[authz_prefix + ".authz.init.services"] = ranger_service_name
  application_properties["{0}.authz.service.{1}.servicetype".format(authz_prefix, ranger_service_name)] = "polaris"
  application_properties[authz_prefix + ".authz.default.policy.source.impl"] = "org.apache.ranger.admin.client.RangerAdminRESTClient"
  if policymgr_mgr_url:
    application_properties[authz_prefix + ".authz.default.policy.rest.url"] = policymgr_mgr_url
  application_properties[authz_prefix + ".authz.default.policy.rest.ssl.config.file"] = format("{polaris_conf_dir}/ranger-policymgr-ssl.xml")
  application_properties[authz_prefix + ".authz.default.policy.pollIntervalMs"] = "30000"
  application_properties[authz_prefix + ".authz.default.policy.cache.dir"] = format("/etc/ranger/{repo_name}/policycache")

  # Audit: forward xasecure.audit.* from ranger-polaris-audit verbatim (passed through unchanged
  # by toRangerProperties). NOTE: Polaris 1.5.0 bundles the Solr audit destination but NOT
  # ranger-audit-dest-hdfs; enabling HDFS audit requires re-adding that dependency in the
  # polaris ranger-extension build (extensions/auth/ranger/impl/build.gradle.kts).
  for ranger_key, ranger_value in ranger_polaris_audit.items():
    if not ranger_key.startswith("xasecure.audit."):
      continue
    audit_value = _resolve_ambari_template_value(ranger_value, ranger_template_values)
    # Skip empty / unresolved values. SmallRye config validation treats an empty string as null
    # (SRCFG00040) for the typed Ranger audit properties (e.g. xasecure.audit.destination.solr.urls
    # when Solr audit is disabled) and aborts Quarkus startup. Omitting the key entirely -- rather
    # than emitting it empty -- is the correct contract for a disabled audit destination.
    if audit_value is None or str(audit_value).strip() == "" or "{{" in str(audit_value) or "}}" in str(audit_value):
      continue
    # Ranger does not expand _HOST in a JAAS principal the way Hadoop's SecurityUtil does for the
    # UGI login below. Left as polaris/_HOST@REALM, the Solr audit client authenticates as a
    # principal that does not exist, so every audit record is dropped — while policy download keeps
    # working, because that uses the UGI principal, which is resolved. The result is a plugin that
    # looks healthy in Ranger Admin and produces no audit trail at all.
    # security_enabled guards current_host, which is only defined on a kerberized cluster -- and a
    # principal is only meaningful there anyway.
    if security_enabled and ranger_key.endswith(".principal") and "_HOST" in str(audit_value):
      audit_value = str(audit_value).replace("_HOST", current_host)
    application_properties["{0}.{1}".format(authz_prefix, ranger_key)] = audit_value

  # Kerberos to Ranger Admin: upstream performs NO explicit keytab login. The embedded plugin
  # (RangerBasePlugin) can self-login via ranger.plugin.<type>.ugi.* (RANGER-5116); we map the
  # Polaris keytab onto the ranger.authz.default.ugi.* layer (re-namespaced to ranger.plugin.polaris.ugi.*)
  # so the admin REST client uses SPNEGO rather than SIMPLE auth. polaris_kerberos_opts already
  # supplies a JAAS login config so the JVM also holds ambient UGI creds as a fallback.
  # TODO(verify-on-kerberized-cluster): confirm the embedded path honors ugi.initialize; if not,
  # rely on ambient UGI + forceSecureEndpointAccess.
  if security_enabled and polaris_jaas_principal and polaris_keytab_path:
    application_properties[authz_prefix + ".authz.default.ugi.initialize"] = "true"
    application_properties[authz_prefix + ".authz.default.ugi.login.type"] = "keytab"
    application_properties[authz_prefix + ".authz.default.ugi.keytab.principal"] = polaris_jaas_principal
    application_properties[authz_prefix + ".authz.default.ugi.keytab.file"] = polaris_keytab_path
    application_properties[authz_prefix + ".authz.default.forceSecureEndpointAccess"] = "true"

  if has_namenode:
    hdfs_user = config['configurations']['hadoop-env']['hdfs_user']
    hdfs_user_keytab = config['configurations']['hadoop-env']['hdfs_user_keytab']
    hdfs_principal_name = config['configurations']['hadoop-env']['hdfs_principal_name']
    hdfs_site = config['configurations']['hdfs-site']
    default_fs = config['configurations']['core-site']['fs.defaultFS']
    dfs_type = default("/clusterLevelParams/dfs_type", "")

    import functools
    from resource_management.libraries.functions.get_not_managed_resources import get_not_managed_resources
    from resource_management.libraries.resources.hdfs_resource import HdfsResource

    HdfsResource = functools.partial(
      HdfsResource,
      user=hdfs_user,
      hdfs_resource_ignore_file="/var/lib/ambari-agent/data/.hdfs_resource_ignore",
      security_enabled=security_enabled,
      keytab=hdfs_user_keytab,
      kinit_path_local=kinit_path_local,
      hadoop_bin_dir=hadoop_bin_dir,
      hadoop_conf_dir=hadoop_conf_dir,
      principal_name=hdfs_principal_name,
      hdfs_site=hdfs_site,
      default_fs=default_fs,
      immutable_paths=get_not_managed_resources(),
      dfs_type=dfs_type,
    )
# Quarkus reads its logging configuration from application.properties. A file called
# logging.properties is the JUL configuration, and Quarkus never looks at it — so every
# quarkus.log.category line written there was silently ignored, and a Ranger plugin that could not
# deliver a single audit record said nothing about it in the log. The categories stay where an
# operator expects to edit them, in the Polaris logging configuration, and are folded in here so
# they take effect. Anything set explicitly in the application properties wins.
for _logging_line in (polaris_logging_properties_content or "").splitlines():
  _logging_line = _logging_line.strip()
  if not _logging_line or _logging_line.startswith("#") or "=" not in _logging_line:
    continue
  _log_key, _log_value = _logging_line.split("=", 1)
  _log_key = _log_key.strip()
  _log_value = _log_value.strip()
  if _log_key.startswith("quarkus.log") and _log_key not in application_properties:
    application_properties[_log_key] = _log_value

smoke_test_user = config['configurations']['cluster-env']['smokeuser']
