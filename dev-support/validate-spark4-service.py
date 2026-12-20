#!/usr/bin/env python3

'''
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
'''

'''
Validates the ODP SPARK4 service definition (stacks/ODP/1.3/services/SPARK4), the stack plumbing it
depends on (stack_packages.json, role_command_order.json, the YARN spark4_shuffle aux-service and
copy_tarball.py), the ambari-server assembly (which must not ship the definition: ODP 1.3.2.0
delivers SPARK4 through the mpack addon) and, optionally, an mpack tarball built from it by
build-spark4-mpack.sh.

Usage:
  dev-support/validate-spark4-service.py [--repo-root DIR] [--mpack TARBALL]

Exits non-zero when any check fails, so it can gate a build.
'''

import argparse
import json
import os
import sys
import tarfile
import tempfile
import warnings
import xml.etree.ElementTree as ET

STACK_SERIES = '1.3'
SERVICE_NAME = 'SPARK4'

# Entries that an mpack tarball must not carry.
FORBIDDEN_MPACK_ENTRIES = ('__pycache__', '.pyc', '.pyo', 'archive.zip')


def check_service_tree(svc_dir, errors, notes, layout='stack'):
    '''Checks the service definition itself. Returns the declared config types and components.

    layout is the directory the definition is installed under on the agent: 'stack' for the stack
    resource of an Ambari server that ships SPARK4 (stacks/ODP/1.3/services/SPARK4), or
    'common-services' for the copy an mpack installs (common-services/SPARK4/<version>).
    '''
    meta = ET.parse(os.path.join(svc_dir, 'metainfo.xml')).getroot()
    service = meta.find('.//service')
    name = service.findtext('name')
    notes.append('service %s %s' % (name, service.findtext('version')))
    if name != SERVICE_NAME:
        errors.append('metainfo.xml declares service %s, expected %s' % (name, SERVICE_NAME))

    components = [c.findtext('name') for c in service.findall('./components/component')]
    notes.append('components: %s' % ', '.join(components))

    # every component needs a script, and every configFile must reference a declared config type
    declared = [t.text for t in service.findall('./configuration-dependencies/config-type')]
    for component in service.findall('./components/component'):
        component_name = component.findtext('name')
        script = component.findtext('./commandScript/script')
        if script and not os.path.exists(os.path.join(svc_dir, 'package', script)):
            errors.append('missing command script for %s: %s' % (component_name, script))
        for config_file in component.findall('./configFiles/configFile'):
            dictionary = config_file.findtext('dictionaryName')
            if dictionary not in declared:
                errors.append('%s configFile %s -> undeclared config type %s'
                              % (component_name, config_file.findtext('fileName'), dictionary))

    service_script = service.findtext('./commandScript/script')
    if not os.path.exists(os.path.join(svc_dir, 'package', service_script)):
        errors.append('missing service command script: %s' % service_script)

    # config types: declared ones need a configuration xml, and the files must be valid XML
    provided = []
    config_dir = os.path.join(svc_dir, 'configuration')
    for file_name in sorted(os.listdir(config_dir)):
        if not file_name.endswith('.xml'):
            continue
        config_type = os.path.splitext(file_name)[0]
        provided.append(config_type)
        try:
            ET.parse(os.path.join(config_dir, file_name))
        except ET.ParseError as exc:
            errors.append('configuration/%s: %s' % (file_name, exc))
    for config_type in declared:
        if config_type not in provided:
            errors.append('declared config type without configuration file: %s' % config_type)
    for config_type in provided:
        if config_type not in declared:
            notes.append('configuration file not declared as dependency (fine if inherited): %s'
                         % config_type)
    notes.append('config types: %d declared, %d files' % (len(declared), len(provided)))

    # quicklinks, themes, alerts and kerberos must only reference what exists
    quicklinks = json.load(open(os.path.join(svc_dir, 'quicklinks/quicklinks.json')))
    for link in quicklinks['configuration']['links']:
        if link['component_name'] not in components:
            errors.append('quicklink %s -> unknown component %s'
                          % (link['name'], link['component_name']))
        site = link['port']['site']
        if site not in provided:
            errors.append('quicklink %s -> unknown site %s' % (link['name'], site))

    theme = json.load(open(os.path.join(svc_dir, 'themes/directories.json')))
    placement = theme['configuration']['placement']
    for entry in placement.get('configs', []) + theme['configuration'].get('widgets', []):
        site = entry['config'].split('/')[0]
        if site not in provided:
            errors.append('theme references unknown site: %s' % entry['config'])

    alerts = json.load(open(os.path.join(svc_dir, 'alerts.json')))[SERVICE_NAME]
    for component_name, component_alerts in alerts.items():
        if component_name != 'service' and component_name not in components:
            errors.append('alert for unknown component: %s' % component_name)
        for alert in component_alerts:
            path = alert['source'].get('path')
            if not path:
                continue
            # the agent resolves a relative alert path under cache/stacks and then
            # cache/common-services (ambari_agent/alerts/script_alert.py): a stack definition must
            # use the stack path (ODP/1.3/services/SPARK4/...), the mpack copy the common-services
            # path (SPARK4/<version>/...), which build-spark4-mpack.sh rewrites
            if layout == 'common-services':
                prefix = '%s/%s/' % (SERVICE_NAME, service.findtext('version'))
            else:
                prefix = 'ODP/%s/services/%s/' % (STACK_SERIES, SERVICE_NAME)
            if not path.startswith(prefix):
                errors.append('alert %s -> path %s must start with %s for the %s layout'
                              % (alert['name'], path, prefix, layout))
                continue
            tail = path[len(prefix):]
            if not os.path.exists(os.path.join(svc_dir, tail)):
                errors.append('alert %s -> missing script %s' % (alert['name'], tail))

    kerberos = json.load(open(os.path.join(svc_dir, 'kerberos.json')))['services'][0]
    for component in kerberos['components']:
        if component['name'] not in components:
            errors.append('kerberos for unknown component: %s' % component['name'])
    for configuration in kerberos['configurations']:
        for site in configuration:
            if site not in provided:
                errors.append('kerberos configuration for unknown site: %s' % site)

    # python sources must compile (params.py, scripts, alerts)
    script_count = 0
    for directory in ('package/scripts', 'package/scripts/alerts'):
        full_dir = os.path.join(svc_dir, directory)
        if not os.path.isdir(full_dir):
            errors.append('missing directory: %s' % directory)
            continue
        for file_name in sorted(os.listdir(full_dir)):
            if not file_name.endswith('.py'):
                continue
            script_count += 1
            path = os.path.join(full_dir, file_name)
            try:
                compile(open(path).read(), path, 'exec')
            except SyntaxError as exc:
                errors.append('%s/%s: %s' % (directory, file_name, exc))
    notes.append('python scripts compiled: %d' % script_count)

    if not os.path.exists(os.path.join(svc_dir, 'package/templates/input.config-spark4.json.j2')):
        errors.append('missing logfeeder template input.config-spark4.json.j2')

    # the tree must stay clean: importing the advisor leaves __pycache__ behind, which must never be
    # committed (and would break the mpack file count in the pipeline)
    for root, directories, files in os.walk(svc_dir):
        for entry in directories + files:
            if entry == '__pycache__' or entry.endswith(('.pyc', '.pyo')):
                errors.append('build artifact in the service definition: %s'
                              % os.path.relpath(os.path.join(root, entry), svc_dir))

    return declared, components


def check_stack_plumbing(repo_root, stack_dir, components, errors, notes):
    '''Checks the stack level wiring the service depends on.'''
    stack_packages = json.load(open(os.path.join(stack_dir, 'properties/stack_packages.json')))['ODP']

    for component in components:
        if component not in stack_packages['stack-select'].get(SERVICE_NAME, {}):
            errors.append('stack-select has no entry for %s' % component)
    spark4_client = stack_packages['stack-select'].get(SERVICE_NAME, {}).get('SPARK4_CLIENT', {})
    package = spark4_client.get('STACK-SELECT-PACKAGE')
    if package != 'spark4-client':
        errors.append('unexpected STACK-SELECT-PACKAGE for SPARK4_CLIENT: %s' % package)
    if 'spark4' not in stack_packages['conf-select']:
        errors.append('conf-select has no spark4 entry')
    if SERVICE_NAME not in stack_packages['conf-select-patching']:
        errors.append('conf-select-patching has no %s entry' % SERVICE_NAME)
    notes.append('stack-select/conf-select entries present for %s' % SERVICE_NAME)

    role_command_order = json.load(open(os.path.join(stack_dir, 'role_command_order.json')))
    for key in ('SPARK4_SERVICE_CHECK-SERVICE_CHECK',):
        if key not in role_command_order['general_deps']:
            errors.append('role_command_order general_deps misses %s' % key)
    for key in ('SPARK4_JOBHISTORYSERVER-START', 'SPARK4_THRIFTSERVER-START'):
        if key not in role_command_order['optional_no_glusterfs']:
            errors.append('role_command_order optional_no_glusterfs misses %s' % key)

    yarn_service = os.path.join(stack_dir, 'services/YARN')
    if not os.path.isdir(yarn_service):
        # YARN is inherited from the ODP base stack version
        yarn_service = os.path.join(os.path.dirname(stack_dir), '1.0/services/YARN')
    if not os.path.isdir(yarn_service):
        errors.append('cannot locate the YARN service definition')
        return
    yarn_site = open(os.path.join(yarn_service, 'configuration/yarn-site.xml')).read()
    for prop in ('yarn.nodemanager.aux-services.spark4_shuffle.class',
                 'yarn.nodemanager.aux-services.spark4_shuffle.classpath'):
        if prop not in yarn_site:
            errors.append('yarn-site.xml misses %s' % prop)

    yarn_params = open(os.path.join(yarn_service, 'package/scripts/params_linux.py')).read()
    for token in ('spark4_shuffle_enabled', 'spark4_shuffle_port'):
        if token not in yarn_params:
            errors.append('YARN params_linux.py misses %s' % token)

    if 'spark4-shuffle' not in open(os.path.join(yarn_service, 'package/scripts/yarn.py')).read():
        errors.append('YARN yarn.py does not write the spark4 shuffle site')

    if 'spark4_shuffle' not in open(os.path.join(yarn_service, 'service_advisor.py')).read():
        errors.append('YARN service_advisor does not manage spark4_shuffle')
    notes.append('YARN spark4_shuffle wiring present')

    # ODP 1.3.2.0 delivers SPARK4 through the mpack addon, not through the stack: ambari-server's
    # packages (deb and rpm, both assembled from server.xml) must not ship the service directory,
    # otherwise the addon symlink that ambari-server install-mpack creates at
    # stacks/ODP/1.3/services/SPARK4 collides with a real directory. The definition stays in the
    # tree as the source of build-spark4-mpack.sh; remove the exclude when the stack ships SPARK4
    # itself (ODP 1.3.3.0 / Ambari 3.x).
    assembly = os.path.join(repo_root, 'ambari-server/src/main/assemblies/server.xml')
    if not os.path.exists(assembly):
        errors.append('cannot locate the ambari-server assembly at %s' % assembly)
    else:
        exclude = '/%s/services/%s' % (STACK_SERIES, SERVICE_NAME)
        found = False
        for file_set in ET.parse(assembly).getroot().findall('fileSets/fileSet'):
            output = file_set.findtext('outputDirectory') or ''
            if not output.endswith('/resources/stacks/${stack.distribution}'):
                continue
            excludes = [(item.text or '').strip() for item in file_set.findall('excludes/exclude')]
            if exclude in excludes and exclude + '/**' in excludes:
                found = True
        if found:
            notes.append('ambari-server packages exclude %s (SPARK4 delivered by the mpack)' % exclude)
        else:
            errors.append('the ambari-server assembly ships %s: the stacks fileSet must exclude %s '
                          'and %s/**, ODP %s delivers SPARK4 through the mpack addon'
                          % (exclude, exclude, exclude, STACK_SERIES))

    # copy_tarball.py lives in ambari-common (ambari-server's python tree is assembled at build time)
    copy_tarball = os.path.join(
        repo_root, 'ambari-common/src/main/python/resource_management/libraries/functions/copy_tarball.py')
    if not os.path.exists(copy_tarball):
        errors.append('cannot locate copy_tarball.py at %s' % copy_tarball)
    else:
        content = open(copy_tarball).read()
        for token in ('"spark4":', '"spark4hive":', '"spark4": "spark4-env"'):
            if token not in content:
                errors.append('copy_tarball.py misses %s' % token)


def check_mpack(tarball, errors, notes):
    '''Validates the layout and the metadata of an mpack tarball built by build-spark4-mpack.sh.'''
    notes.append('mpack: %s' % tarball)
    work_dir = tempfile.mkdtemp(prefix='spark4-mpack-')
    with tarfile.open(tarball) as archive:
        members = archive.getnames()
        for member in members:
            if any(forbidden in member for forbidden in FORBIDDEN_MPACK_ENTRIES):
                errors.append('mpack carries a build artifact: %s' % member)
        with warnings.catch_warnings():
            # newer pythons warn about the legacy extraction behaviour; the tarball is built locally
            warnings.simplefilter('ignore', RuntimeWarning)
            archive.extractall(work_dir)

    roots = sorted(set(member.split('/')[0] for member in members if member.strip('/')))
    if len(roots) != 1:
        errors.append('mpack must have a single top level directory, found: %s' % roots)
        return
    mpack_root = os.path.join(work_dir, roots[0])
    metadata_path = os.path.join(mpack_root, 'mpack.json')
    if not os.path.exists(metadata_path):
        errors.append('mpack has no mpack.json')
        return

    metadata = json.load(open(metadata_path))
    notes.append('mpack version: %s' % metadata.get('version'))

    prerequisites = metadata.get('prerequisites', {})
    if 'min_ambari_version' not in prerequisites:
        errors.append('mpack.json prerequisites must use min_ambari_version: setupMpacks.py ignores '
                      'the dashed spelling, so the check would be silently skipped')
    if 'min_stack_versions' not in prerequisites:
        errors.append('mpack.json prerequisites must declare min_stack_versions')
    for key in ('min_ambari_version', 'max_ambari_version'):
        # setupMpacks.py runs compare_versions() on both keys whenever they are present, and an
        # empty string makes it raise ValueError('invalid literal for int() with base 10: ...')
        if key in prerequisites and not str(prerequisites[key]).strip():
            errors.append('mpack.json prerequisites %s is empty: setupMpacks.py compares it with '
                          'compare_versions() and raises on an empty value; omit the key instead' % key)
    for entry in prerequisites.get('min_stack_versions', []):
        if entry.get('stack_name') != 'ODP':
            errors.append('unexpected min_stack_versions stack_name: %s' % entry.get('stack_name'))

    artifact_types = [artifact.get('type') for artifact in metadata.get('artifacts', [])]
    for artifact_type in ('service-definitions', 'stack-addon-service-definitions'):
        if artifact_type not in artifact_types:
            errors.append('mpack.json misses the %s artifact' % artifact_type)

    service_versions = []
    for artifact in metadata.get('artifacts', []):
        service_versions.extend(artifact.get('service_versions_map', []))
    if not service_versions:
        errors.append('mpack.json has no service_versions_map')
    for entry in service_versions:
        if entry.get('service_name') != SERVICE_NAME:
            errors.append('service_versions_map declares %s, expected %s'
                          % (entry.get('service_name'), SERVICE_NAME))
        stacks = [(s.get('stack_name'), s.get('stack_version'))
                  for s in entry.get('applicable_stacks', [])]
        if ('ODP', STACK_SERIES) not in stacks:
            errors.append('service_versions_map is not applicable to ODP %s: %s' % (STACK_SERIES, stacks))
        service_version = str(entry.get('service_version'))
        common = os.path.join(mpack_root, 'common-services', SERVICE_NAME, service_version)
        addon = os.path.join(mpack_root, 'addon-services', SERVICE_NAME, service_version)
        for path, label in ((common, 'common-services'), (addon, 'addon-services')):
            if not os.path.isdir(path):
                errors.append('mpack misses %s/%s/%s' % (label, SERVICE_NAME, service_version))
        if not os.path.exists(os.path.join(addon, 'metainfo.xml')):
            errors.append('addon-services/%s/%s has no metainfo.xml' % (SERVICE_NAME, service_version))
        if os.path.isdir(common):
            # the packaged copy must be as valid as the stack one, with the alert paths the agent
            # resolves under cache/common-services
            check_service_tree(common, errors, notes, layout='common-services')


def main():
    parser = argparse.ArgumentParser(
        description='Validate the ODP SPARK4 service definition and, optionally, its mpack')
    parser.add_argument('--repo-root',
                        default=os.path.dirname(os.path.dirname(os.path.abspath(__file__))),
                        help='root of the ambari repository (default: the parent of dev-support)')
    parser.add_argument('--mpack', help='mpack tarball to validate as well')
    options = parser.parse_args()

    errors, notes = [], []
    stack_dir = os.path.join(options.repo_root, 'ambari-server/src/main/resources/stacks/ODP',
                             STACK_SERIES)
    service_dir = os.path.join(stack_dir, 'services', SERVICE_NAME)
    if not os.path.isdir(service_dir):
        print('ERROR: no service definition at %s' % service_dir)
        return 1

    declared, components = check_service_tree(service_dir, errors, notes)
    check_stack_plumbing(options.repo_root, stack_dir, components, errors, notes)
    if options.mpack:
        check_mpack(options.mpack, errors, notes)

    print('\n'.join(notes))
    print('')
    if errors:
        print('ERRORS (%d):' % len(errors))
        print('\n'.join(' - ' + error for error in errors))
        return 1
    print('VALIDATION PASSED')
    return 0


if __name__ == '__main__':
    sys.exit(main())
