"""Activation guards and selective rollback. No real kubectl/SSH/host mutations."""
import ast
import base64
import copy
import datetime
import uuid
import hashlib
import json
import os
from pathlib import Path
import runpy
import subprocess
import sys
import tempfile
import unittest
from unittest import mock

REPO = Path(__file__).resolve().parents[2]
SCRIPT = REPO / 'deploy/scripts/activate-secondary-workloads.sh'


def apply_patch(document, operations):
    """Small JSON Patch fixture: rejects failed tests, changes real dictionaries."""
    result = copy.deepcopy(document)
    for operation in operations:
        parts = [part.replace('~1', '/').replace('~0', '~') for part in operation['path'].split('/')[1:]]
        parent = result
        for key in parts[:-1]:
            parent = parent[key]
        key = parts[-1]
        if operation['op'] == 'test':
            if parent.get(key) != operation['value']:
                raise ValueError('JSON_PATCH_CONFLICT')
        elif operation['op'] == 'remove':
            del parent[key]
        else:
            parent[key] = copy.deepcopy(operation['value'])
    return result


class ClusterFixture:
    """Only the external subprocess boundary is replaced; checkpoints/patches are real."""
    def __init__(self, test, epoch=None):
        self.test, self.nodes, self.configs, self.facts = test, {}, {}, {}
        self.fail_inspect = None
        self.bad_api_budget = False
        self.api_lag_reads = 0
        self.fail_rollout = None
        self.empty_endpoints = False
        self.events = [{'metadata': {'uid': 'old-oom', 'resourceVersion': '1'}, 'reason': 'SystemOOM',
                        'involvedObject': {'name': 'ft176'}}]
        self.helper_before = {}
        self.workloads = {name: test.workload(name) for name in ('assistant-service', 'user-service', 'event-service')}
        self.before_workloads = copy.deepcopy(self.workloads)
        self.hpas = {name: {'metadata': {'name': name, 'uid': name + '-hpa-uid'}, 'spec': {
            'scaleTargetRef': {'apiVersion': 'apps/v1', 'kind': 'Deployment', 'name': name},
            'minReplicas': count, 'maxReplicas': count}} for name, count in (('event-service', 4), ('user-service', 1))}
        self.hpas['booking-service'] = {'metadata': {'name': 'booking-service', 'uid': 'booking-hpa-uid'}, 'spec': {
            'scaleTargetRef': {'apiVersion': 'apps/v1', 'kind': 'Deployment', 'name': 'booking-service'},
            'minReplicas': 2, 'maxReplicas': 7, 'metrics': [{'type': 'Resource', 'resource': {'name': 'cpu',
                'target': {'type': 'Utilization', 'averageUtilization': 60}}}],
            'behavior': {'scaleUp': {'stabilizationWindowSeconds': 0, 'selectPolicy': 'Max',
                'policies': [{'type': 'Pods', 'value': 2, 'periodSeconds': 30}]}}}}
        self.root = test.root / 'app'
        state = self.root / 'state/k8s'
        state.mkdir(parents=True)
        (state / 'capacity-profile.env').write_text('K8S_CAPACITY_PROFILE=k6-full-flow\n')
        (state / 'datastore-epoch.json').write_text(json.dumps(epoch or {'epoch': 'fixture-epoch', 'endpoints': {'PG_RW_HOST': '10.0.0.1'}}))
        (state / 'event-service').mkdir()
        self.pointer = state / 'event-service/current'
        self.pointer.write_text('1790000000-aaaaaaaaaaaa-1\n')
        inventory_nodes, application_nodes = [], []
        for index, name in enumerate(('ft176', 'ft197', 'ft205', 'ft254', 'ft0', 'ft12', 'ft126', 'ft183', 'ft243', 'ft7')):
            node = copy.deepcopy(test.node)
            node['metadata'].update(name=name, uid=str(uuid.uuid5(uuid.NAMESPACE_DNS, name)))
            node['status']['addresses'][0]['address'] = '10.0.0.' + str(index + 1)
            node['status']['allocatable'] = {'cpu': '2', 'memory': '7962816Ki'}
            if index >= 4:
                node['metadata']['labels']['flash-ticket/role'] = 'application'
                node['spec'] = {}
            self.nodes[name] = node
            self.configs[name] = {key: None for key in test.module['CONFIG_KEYS']}
            self.configs[name].update(copy.deepcopy(test.binding['kubeletConfig']))
            self.facts[name] = {'hostname': 'ip-fixture', 'internalIPs': ['10.0.0.' + str(index + 1)],
                'cpuMilli': 2000, 'memoryBytes': 8153923584, 'cpuQuota': 'max', 'cpuPeriod': 100000,
                'memoryMax': '8153923584', 'memoryCurrent': 134217728, 'datastores': [{
                    'name': '/datastore', 'pid': 42, 'startedAt': '2026-11-30T11:00:00Z', 'status': 'running',
                    'health': 'healthy', 'healthEnd': datetime.datetime.now(datetime.timezone.utc).isoformat(),
                    'cgroup': '0::/system.slice/docker-fixture.scope'}]}
            if index < 4:
                inventory_nodes.append({'name': name, 'uid': node['metadata']['uid'],
                    'internalIP': node['status']['addresses'][0]['address'], 'ssh': {
                        'address': '192.0.2.' + str(index + 1), 'user': 'ubuntu',
                        'identityFile': str(test.root / 'key'), 'knownHostsFile': str(test.root / 'known_hosts'),
                        'hostKeyAlias': name, 'hostKeySHA256': 'SHA256:' + 'a' * 43}})
            else:
                application_nodes.append({'name': name, 'uid': node['metadata']['uid']})
        self.inventory = {'version': 1, 'operation': 'fixture-operation', 'clusterUID': 'cluster-fixture',
            'exclusiveWindow': True, 'nodes': inventory_nodes, 'applicationNodes': application_nodes,
            'backendEndpoints': [{'host': next(iter(epoch['endpoints'].values())) if epoch else '10.0.0.1', 'port': 5432}]}
        self.before_nodes = copy.deepcopy(self.nodes)
        test.module['command'] = self.command
        self.actor = test.module['Activation'](self.inventory, REPO, self.root, SCRIPT)

    def pods(self, service):
        count = self.workloads[service]['spec']['replicas'] if service in self.workloads else 2
        return [{'metadata': {'name': service + '-' + str(index), 'uid': service + '-uid-' + str(index),
                 'namespace': 'flash-ticket'}, 'spec': {'nodeName': 'ft0'}, 'status': {'phase': 'Running',
                 'containerStatuses': [{'name': service, 'ready': True, 'restartCount': 0}]}} for index in range(count)]

    def command(self, args, input_text=None):
        if args[:2] == ['ssh-keygen', '-F']:
            return 'fixture-host ssh-ed25519 AAAAFixture\n'
        if args[:2] == ['ssh-keygen', '-lf']:
            return '256 SHA256:' + 'a' * 43 + ' fixture-host (ED25519)\n'
        if args[0] == 'ssh':
            payload = ast.literal_eval(input_text.splitlines()[0].split(' = ', 1)[1])
            for name, content in payload['files'].items():
                if hashlib.sha256(base64.b64decode(content)).hexdigest() != payload['hashes'][name]:
                    raise ValueError('RPC_CHECKSUM_INVALID')
            binding = json.loads(base64.b64decode(payload['files']['binding.json']))
            name, action = binding['name'], payload['action']
            if action == 'inspect' and name == self.fail_inspect:
                raise ValueError('SSH_TIMEOUT_FIXTURE')
            if action == 'apply':
                self.helper_before[name] = copy.deepcopy((self.nodes[name], self.configs[name], self.facts[name]))
                self.nodes[name]['status']['allocatable'] = {'cpu': '500m', 'memory': '3145728Ki'}
                self.configs[name]['systemReserved'] = {'cpu': '1000m' if self.bad_api_budget else '1500m', 'memory': '4932698112'}
                self.facts[name].update(cpuQuota='50000', memoryMax='3221225472')
            if action == 'rollback':
                labels = copy.deepcopy(self.nodes[name]['metadata']['labels'])
                self.nodes[name], self.configs[name], self.facts[name] = copy.deepcopy(self.helper_before[name])
                self.nodes[name]['metadata']['labels'] = labels
                return json.dumps({'rolledBack': True, 'node': name})
            facts = copy.deepcopy(self.facts[name])
            return json.dumps(facts if action == 'inspect' else {
                'hostVerified': True, 'apiVerified': False, 'node': name, 'facts': facts})
        if args[0] != 'kubectl':
            raise AssertionError('Unexpected external command')
        args = list(args[1:])
        if args[:1] == ['-n']:
            args = args[2:]
        if args[0] == 'wait':
            return 'Ready\n'
        if args[:2] == ['rollout', 'status']:
            name = args[2].split('/')[1]
            if name == self.fail_rollout:
                self.fail_rollout = None
                raise ValueError('ROLLOUT_FAILED_FIXTURE')
            return 'successfully rolled out\n'
        if args[0] == 'exec':
            return '6\n2\n' if args[-3:] == ['printenv', 'PG_WRITE_POOL_SIZE', 'PG_READ_POOL_SIZE'] else '10.43.0.10 discovery-server.flash-ticket.svc.cluster.local\n'
        if args[0] == 'patch':
            kind, name = args[1:3]
            operations = json.loads(Path(args[args.index('--patch-file') + 1]).read_text())
            objects = self.nodes if kind == 'node' else self.workloads
            objects[name] = apply_patch(objects[name], operations)
            return 'patched\n'
        if args[:2] == ['get', '--raw']:
            name = args[2].split('/')[4]
            return json.dumps({'kubeletconfig': self.configs[name]})
        if args[0] == 'get':
            kind = args[1]
            if kind == 'namespace': return json.dumps({'metadata': {'uid': 'cluster-fixture'}})
            if kind == 'node':
                node = copy.deepcopy(self.nodes[args[2]])
                if self.api_lag_reads and node['status']['allocatable']['cpu'] == '500m':
                    self.api_lag_reads -= 1
                    node['status']['allocatable'] = {'cpu': '2', 'memory': '7962816Ki'}
                return json.dumps(node)
            if kind == 'deployment': return json.dumps(self.workloads[args[2]])
            if kind == 'hpa':
                return json.dumps({'items': list(self.hpas.values())} if args[2] == '-o' else self.hpas[args[2]])
            if kind == 'events': return json.dumps({'items': self.events})
            if kind == 'pods':
                if '-A' in args:
                    return json.dumps({'items': [{'metadata': {'name': 'coredns', 'uid': 'dns-uid', 'namespace': 'kube-system'},
                        'spec': {'nodeName': 'ft176'}, 'status': {'phase': 'Running',
                        'containerStatuses': [{'name': 'coredns', 'ready': True, 'restartCount': 0}]}}]})
                return json.dumps({'items': self.pods(args[args.index('-l') + 1].split('=')[1])})
            if kind == 'endpointslices':
                service = args[args.index('-l') + 1].split('=')[1]
                endpoints = [] if self.empty_endpoints else [{'conditions': {'ready': True},
                    'targetRef': {'kind': 'Pod', 'uid': pod['metadata']['uid']}} for pod in self.pods(service)]
                return json.dumps({'items': [{'endpoints': endpoints}]})
        raise AssertionError('Unexpected kubectl fixture command: ' + repr(args))


class ActivationTests(unittest.TestCase):
    def setUp(self):
        if not SCRIPT.is_file():
            self.fail('secondary activation implementation is missing')
        source = SCRIPT.read_text(encoding='utf-8').split("<<'PY'\n", 1)[1].rsplit('\nPY', 1)[0]
        self.addCleanup(mock.patch.stopall)
        self.module = {'__name__': 'activation_fixture', '__file__': str(SCRIPT)}
        exec(compile(source, str(SCRIPT), 'exec'), self.module)
        self.module['POLICY'] = runpy.run_path(str(REPO / 'deploy/scripts/k6-capacity-profile.py'))
        self.module['NODE_POLICY'] = runpy.run_path(str(REPO / 'deploy/scripts/datastore-pod-budget.py'))
        self.profile = self.module['POLICY']['load_profile'](REPO)
        self.binding = {'name': 'ft176', 'uid': '11111111-2222-3333-4444-555555555555',
                        'internalIP': '10.80.1.147', 'capacityCpuMilli': 2000,
                        'capacityMemoryBytes': 8153923584, 'role': 'postgres-standby',
                        'kubeletConfig': {'cgroupDriver': 'systemd', 'cgroupsPerQOS': True,
                            'enforceNodeAllocatable': ['pods'], 'evictionHard': {'nodefs.available': '5%'}}}
        self.node = {'metadata': {'name': 'ft176', 'uid': self.binding['uid'], 'labels': {
                        'flash-ticket/role': 'postgres-standby', 'unrelated': 'kept'}},
                     'spec': {'taints': [{'key': 'flash-ticket.io/dedicated', 'value': 'datastore', 'effect': 'NoSchedule'}]},
                     'status': {'addresses': [{'type': 'InternalIP', 'address': '10.80.1.147'}],
                        'capacity': {'cpu': '2', 'memory': '7962816Ki'},
                        'allocatable': {'cpu': '500m', 'memory': '3145728Ki'},
                        'conditions': [{'type': 'Ready', 'status': 'True'},
                                       {'type': 'MemoryPressure', 'status': 'False'},
                                       {'type': 'DiskPressure', 'status': 'False'},
                                       {'type': 'PIDPressure', 'status': 'False'}]}}
        self.report = {'hostVerified': True, 'apiVerified': False, 'node': 'ft176',
                       'facts': {'cpuQuota': '50000', 'cpuPeriod': 100000, 'memoryMax': '3221225472'}}
        self.config = copy.deepcopy(self.binding['kubeletConfig'])
        self.config['systemReserved'] = {'cpu': '1500m', 'memory': '4932698112'}
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)

    def workload(self, service='event-service'):
        cpu, memory, limit, replicas = {'assistant-service': ('200m', '512Mi', '768Mi', 1),
            'user-service': ('100m', '384Mi', '768Mi', 1),
            'event-service': ('350m', '512Mi', '1024Mi', 4)}[service]
        return {'metadata': {'name': service, 'uid': 'workload-uid'}, 'spec': {
            'replicas': replicas, 'template': {'metadata': {'labels': {'app.kubernetes.io/name': service}},
                'spec': {'nodeSelector': {'flash-ticket/role': 'application'}, 'containers': [{
                    'name': service, 'image': 'ghcr.io/fixture/app@sha256:' + 'a' * 64,
                    'envFrom': [{'secretRef': {'name': service + '-env'}}],
                    'resources': {'requests': {'cpu': cpu, 'memory': memory}, 'limits': {'memory': limit}},
                    'readinessProbe': {'httpGet': {'path': '/actuator/health/readiness', 'port': 8080}}}]}}}}

    def test_eligibility_requires_host_and_fresh_api_budget(self):
        for change in ('host', 'quota', 'memory', 'config', 'ready', 'uid', 'control-plane'):
            node, report, config = copy.deepcopy(self.node), copy.deepcopy(self.report), copy.deepcopy(self.config)
            if change == 'host': report['hostVerified'] = False
            if change == 'quota': report['facts']['cpuQuota'] = 'max'
            if change == 'memory': node['status']['allocatable']['memory'] = '4Gi'
            if change == 'config': config['systemReserved']['cpu'] = '1000m'
            if change == 'ready': node['status']['conditions'][0]['status'] = 'False'
            if change == 'uid': node['metadata']['uid'] = 'new-node'
            if change == 'control-plane': node['metadata']['labels']['node-role.kubernetes.io/control-plane'] = 'true'
            with self.subTest(change=change), self.assertRaises(ValueError):
                self.module['datastore_labels_patch'](node, self.binding, report, config, self.profile)
            self.assertNotIn('flash-ticket.io/secondary-eligible', node['metadata']['labels'])

    def test_concurrent_node_taint_edit_is_rejected_before_eligibility(self):
        patch = self.module['datastore_labels_patch'](self.node, self.binding, self.report, self.config, self.profile)
        concurrent = copy.deepcopy(self.node)
        concurrent['spec']['taints'] = []
        with self.assertRaisesRegex(ValueError, 'JSON_PATCH_CONFLICT'):
            apply_patch(concurrent, patch)
        self.assertNotIn('flash-ticket.io/secondary-eligible', concurrent['metadata']['labels'])

    def test_eligible_node_preserves_roles_taints_cordon_and_unrelated_labels(self):
        patch = self.module['datastore_labels_patch'](self.node, self.binding, self.report, self.config, self.profile)
        changed = apply_patch(self.node, patch)
        self.assertEqual(changed['metadata']['labels']['flash-ticket.io/secondary-eligible'], 'true')
        self.assertEqual(changed['metadata']['labels']['flash-ticket.io/secondary-pool'], 'limited')
        self.assertEqual(changed['metadata']['labels']['flash-ticket/role'], 'postgres-standby')
        self.assertEqual(changed['metadata']['labels']['unrelated'], 'kept')
        self.assertEqual(changed['spec'], self.node['spec'])
        self.assertFalse(self.report['apiVerified'])  # Controller must not trust an RPC's API claim.

    def test_pressure_and_wrong_taint_fail_before_eligibility(self):
        for change in ('pressure', 'taint', 'cordon', 'ip'):
            node = copy.deepcopy(self.node)
            if change == 'pressure': node['status']['conditions'][1]['status'] = 'True'
            if change == 'taint': node['spec']['taints'] = []
            if change == 'cordon': node['spec']['unschedulable'] = True
            if change == 'ip': node['status']['addresses'][0]['address'] = '10.99.0.1'
            with self.subTest(change=change), self.assertRaises(ValueError):
                self.module['datastore_labels_patch'](node, self.binding, self.report, self.config, self.profile)

    def test_config_only_patch_preserves_images_resources_env_probes_and_replicas(self):
        for service in ('assistant-service', 'user-service', 'event-service'):
            before = self.workload(service)
            patch = self.module['workload_patch'](service, before, self.profile)
            changed = apply_patch(before, patch)
            self.assertEqual(changed['spec']['replicas'], before['spec']['replicas'])
            self.assertEqual(changed['spec']['template']['spec']['containers'], before['spec']['template']['spec']['containers'])
            self.assertEqual(changed['spec']['template']['spec']['nodeSelector'], {'flash-ticket.io/secondary-eligible': 'true'})
            self.assertNotIn('requiredDuringSchedulingIgnoredDuringExecution', changed['spec']['template']['spec']['affinity']['nodeAffinity'])
            self.assertEqual(patch[0], {'op': 'test', 'path': '/metadata/uid', 'value': 'workload-uid'})
            self.assertTrue(any(item['op'] == 'test' and item['path'] == '/spec/template' for item in patch))

    def test_api_canonical_memory_units_do_not_cause_false_resource_drift(self):
        before = self.workload()
        before['spec']['template']['spec']['containers'][0]['resources']['limits']['memory'] = '1Gi'
        changed = apply_patch(before, self.module['workload_patch']('event-service', before, self.profile))
        self.assertEqual(changed['spec']['template']['spec']['containers'], before['spec']['template']['spec']['containers'])

    def test_workload_patch_rejects_main_service_resource_drift_and_pinning(self):
        before = self.workload()
        for service, mutation in (('booking-service', None), ('event-service', 'cpu'), ('event-service', 'toleration')):
            changed = copy.deepcopy(before)
            if mutation == 'cpu': changed['spec']['template']['spec']['containers'][0]['resources']['requests']['cpu'] = '100m'
            if mutation == 'toleration': changed['spec']['template']['spec']['tolerations'] = [{'operator': 'Exists'}]
            with self.subTest(service=service, mutation=mutation), self.assertRaises(ValueError):
                self.module['workload_patch'](service, changed, self.profile)

    def test_concurrent_template_edit_is_rejected_not_overwritten(self):
        before = self.workload()
        patch = self.module['workload_patch']('event-service', before, self.profile)
        concurrent = copy.deepcopy(before)
        concurrent['spec']['template']['spec']['containers'][0]['image'] = 'new-image'
        with self.assertRaisesRegex(ValueError, 'JSON_PATCH_CONFLICT'):
            apply_patch(concurrent, patch)
        self.assertEqual(concurrent['spec']['template']['spec']['containers'][0]['image'], 'new-image')

    def test_snapshot_does_not_store_env_or_mutate_revision_pointers(self):
        before = self.workload()
        before['spec']['template']['spec']['containers'][0]['env'] = [{'name': 'PASSWORD', 'value': 'fixture-sensitive-value'}]
        snapshot = self.module['workload_snapshot'](before)
        self.assertNotIn('fixture-sensitive-value', json.dumps(snapshot))
        changed = apply_patch(before, self.module['workload_patch']('event-service', before, self.profile))
        snapshot['afterDigest'] = self.module['template_digest'](changed)
        restored = apply_patch(changed, self.module['workload_rollback_patch'](changed, snapshot))
        self.assertEqual(restored, before)

    def test_rollback_conflict_keeps_foreign_template_edits(self):
        before = self.workload()
        changed = apply_patch(before, self.module['workload_patch']('event-service', before, self.profile))
        snapshot = self.module['workload_snapshot'](before)
        snapshot['afterDigest'] = self.module['template_digest'](changed)
        changed['spec']['template']['spec']['containers'][0]['image'] = 'concurrent-image'
        with self.assertRaisesRegex(ValueError, 'ROLLBACK_CONFLICT'):
            self.module['workload_rollback_patch'](changed, snapshot)
        self.assertEqual(changed['spec']['template']['spec']['containers'][0]['image'], 'concurrent-image')

    def test_label_rollback_removes_only_owned_labels_and_rejects_conflict(self):
        after = apply_patch(self.node, self.module['datastore_labels_patch'](
            self.node, self.binding, self.report, self.config, self.profile))
        after['metadata']['labels']['another-controller'] = 'new'
        owned = {'flash-ticket.io/secondary-eligible': 'true', 'flash-ticket.io/secondary-pool': 'limited'}
        patch = self.module['labels_rollback_patch'](after, self.node['metadata']['labels'], owned, self.binding['uid'])
        restored = apply_patch(after, patch)
        self.assertEqual(restored['metadata']['labels']['another-controller'], 'new')
        self.assertNotIn('flash-ticket.io/secondary-eligible', restored['metadata']['labels'])
        after['metadata']['labels']['flash-ticket.io/secondary-pool'] = 'someone-else'
        with self.assertRaisesRegex(ValueError, 'ROLLBACK_CONFLICT'):
            self.module['labels_rollback_patch'](after, self.node['metadata']['labels'], owned, self.binding['uid'])

    def test_inventory_refuses_missing_transport_wrong_nodes_and_unpinned_trust(self):
        inventory = {'version': 1, 'operation': 'fixture-1', 'clusterUID': 'cluster-uid', 'exclusiveWindow': True,
            'nodes': [{'name': name, 'uid': self.binding['uid'], 'internalIP': '10.0.0.1',
                'ssh': {'address': '192.0.2.1', 'user': 'ubuntu', 'identityFile': '/protected/key',
                        'knownHostsFile': '/protected/known_hosts', 'hostKeyAlias': name,
                        'hostKeySHA256': 'SHA256:' + 'a' * 43}}
                for name in ('ft176', 'ft197', 'ft205', 'ft254')],
            'applicationNodes': [{'name': name, 'uid': 'uid-' + name} for name in ('ft0', 'ft12', 'ft126', 'ft183', 'ft243', 'ft7')],
            'backendEndpoints': [{'host': '10.0.0.1', 'port': 5432}]}
        for mutation in ('ssh', 'control', 'trust', 'empty-backends', 'operation'):
            changed = copy.deepcopy(inventory)
            if mutation == 'ssh': changed['nodes'][0].pop('ssh')
            if mutation == 'control': changed['nodes'][0]['name'] = 'ft84'
            if mutation == 'trust': changed['nodes'][0]['ssh']['hostKeySHA256'] = ''
            if mutation == 'empty-backends': changed['backendEndpoints'] = []
            if mutation == 'operation': changed['operation'] = '../release'
            with self.subTest(mutation=mutation), self.assertRaises(ValueError):
                self.module['validate_inventory'](changed)

    def test_apply_accepts_api_defaulted_hpa_and_only_changes_owned_placement(self):
        fixture = ClusterFixture(self)
        mock.patch.object(self.module['time'], 'sleep', return_value=None).start()
        fixture.actor.apply()
        self.assertEqual(fixture.actor.saved['phase'], 'active')
        for name in ('ft176', 'ft197', 'ft205', 'ft254'):
            self.assertEqual(fixture.nodes[name]['status']['allocatable'], {'cpu': '500m', 'memory': '3145728Ki'})
        for name, before in fixture.before_workloads.items():
            changed = fixture.workloads[name]
            self.assertEqual(changed['spec']['replicas'], before['spec']['replicas'])
            self.assertEqual(changed['spec']['template']['spec']['containers'], before['spec']['template']['spec']['containers'])
        self.assertEqual(fixture.pointer.read_text(), '1790000000-aaaaaaaaaaaa-1\n')
        fixture.actor.rollback()
        self.assertEqual(fixture.actor.saved['phase'], 'rolled-back')
        self.assertEqual(fixture.workloads, fixture.before_workloads)
        self.assertEqual(fixture.nodes, fixture.before_nodes)

    def admission_fixture(self):
        fixture = ClusterFixture(self)
        mock.patch.object(self.module['time'], 'sleep', return_value=None).start()
        fixture.actor.apply()
        policy = self.module['POLICY']
        self.assertTrue(callable(policy.get('check_secondary_admission')), 'missing activation admission')
        metadata = {'name': 'k6-full-flow', 'version': 2, 'phase': 'final',
            'service': 'event-service', 'replicas': 4, 'minReplicas': 4, 'maxReplicas': 4,
            'writerMax': 2, 'readerMax': 4, 'placementMode': 'secondary-preferred-v1',
            'datastoreEpoch': 'fixture-epoch'}
        return fixture, policy, metadata

    def test_cd_accepts_real_active_checkpoint_and_equivalent_node_quantities(self):
        fixture, policy, metadata = self.admission_fixture()
        saved = json.loads(fixture.actor.path.read_text())
        self.assertEqual(saved['clusterUID'], 'cluster-fixture')
        fixture.nodes['ft176']['status']['allocatable'] = {'cpu': '0.5', 'memory': '3Gi'}
        policy['check_secondary_admission'](metadata, saved, list(fixture.nodes.values()),
            'cluster-fixture', fixture.actor.epoch, fixture.actor.hashes['deploy/k8s/profiles/k6-full-flow/profile.json'])

    def test_cd_rejects_unactivated_checkpoint_and_node_drift(self):
        fixture, policy, metadata = self.admission_fixture()
        profile_hash = fixture.actor.hashes['deploy/k8s/profiles/k6-full-flow/profile.json']
        for mutation in ('preflight', 'failed', 'rolled-back', 'rollback-needs-input', 'missing-cluster',
                'cluster', 'epoch', 'hash', 'binding', 'uid', 'ip', 'role', 'eligible',
                'pool', 'taint', 'extra-taint', 'application-taint', 'cpu', 'memory', 'pressure', 'cordon', 'control', 'extra-eligible'):
            saved, nodes = copy.deepcopy(fixture.actor.saved), copy.deepcopy(fixture.nodes)
            node = nodes['ft176']
            if mutation in ('preflight', 'failed', 'rolled-back', 'rollback-needs-input'): saved['phase'] = mutation
            if mutation == 'missing-cluster': saved.pop('clusterUID', None)
            if mutation == 'cluster': saved['clusterUID'] = 'other-cluster'
            if mutation == 'epoch': saved['epoch']['epoch'] = 'other-epoch'
            if mutation == 'hash': saved['hashes']['deploy/k8s/profiles/k6-full-flow/profile.json'] = '0' * 64
            if mutation == 'binding': saved['bindings'].pop('ft7')
            if mutation == 'uid': node['metadata']['uid'] = 'replaced-node'
            if mutation == 'ip': node['status']['addresses'] = []
            if mutation == 'role': node['metadata']['labels']['flash-ticket/role'] = 'application'
            if mutation == 'eligible': nodes['ft7']['metadata']['labels'].pop('flash-ticket.io/secondary-eligible')
            if mutation == 'pool': nodes['ft7']['metadata']['labels']['flash-ticket.io/secondary-pool'] = 'limited'
            if mutation == 'taint': node['spec']['taints'] = []
            if mutation == 'extra-taint': node['spec']['taints'].append({'key': 'maintenance', 'effect': 'NoSchedule'})
            if mutation == 'application-taint': nodes['ft7']['spec']['taints'] = [{'key': 'maintenance', 'effect': 'NoExecute'}]
            if mutation == 'cpu': node['status']['allocatable']['cpu'] = '2'
            if mutation == 'memory': node['status']['allocatable']['memory'] = '4Gi'
            if mutation == 'pressure': node['status']['conditions'][1]['status'] = 'True'
            if mutation == 'cordon': node['spec']['unschedulable'] = True
            if mutation == 'control': node['metadata']['labels']['node-role.kubernetes.io/control-plane'] = 'true'
            if mutation == 'extra-eligible':
                nodes['ft84'] = copy.deepcopy(node)
                nodes['ft84']['metadata']['name'] = 'ft84'
            with self.subTest(mutation=mutation), self.assertRaisesRegex(ValueError, 'SECONDARY_'):
                policy['check_secondary_admission'](metadata, saved, list(nodes.values()),
                    'cluster-fixture', fixture.actor.epoch, profile_hash)

    def test_admission_files_require_unique_protected_untampered_activation(self):
        fixture, policy, metadata = self.admission_fixture()
        revision = self.root / 'revision'
        revision.mkdir(mode=0o700)
        for name, document in (('capacity-profile.json', metadata),
                ('secondary-nodes.json', {'items': list(fixture.nodes.values())}),
                ('secondary-cluster.json', {'metadata': {'uid': 'cluster-fixture'}})):
            (revision / name).write_text(json.dumps(document))
        operations = fixture.root / 'operations'
        # Fixture executes embedded Python, so emulate the Bash entrypoint's umask077.
        for path in (operations, *operations.rglob('*')):
            path.chmod(0o700 if path.is_dir() else 0o600)
        check = lambda: policy['check_secondary_files'](revision, fixture.actor.state, REPO, fixture.root)
        check()
        original = fixture.actor.path.read_bytes()
        for phase in ('preflight', 'failed', 'rolled-back', 'rollback-needs-input'):
            saved = json.loads(original)
            saved['phase'] = phase
            fixture.actor.path.write_text(json.dumps(saved))
            with self.subTest(phase=phase), self.assertRaisesRegex(ValueError, 'SECONDARY_ACTIVATION_REQUIRED'):
                check()
        fixture.actor.path.write_bytes(original)
        import shutil
        duplicate = operations / 'duplicate'
        shutil.copytree(fixture.actor.root, duplicate)
        with self.assertRaisesRegex(ValueError, 'SECONDARY_ACTIVATION_AMBIGUOUS'):
            check()
        shutil.rmtree(duplicate)
        frozen = fixture.actor.root / 'bundle/deploy/k8s/profiles/k6-full-flow/profile.json'
        frozen.write_text('{}')
        with self.assertRaisesRegex(ValueError, 'SECONDARY_PROFILE_MISMATCH'):
            check()
        frozen.write_bytes((REPO / 'deploy/k8s/profiles/k6-full-flow/profile.json').read_bytes())
        # Malformed local checkpoint must fail closed without a raw Python traceback.
        for document in ([], {'phase': 'active', 'format': 1, 'bindings': {name: [] for name in fixture.nodes}},
                {**json.loads(original), 'hashes': []}):
            fixture.actor.path.write_text(json.dumps(document))
            result = subprocess.run([sys.executable, '-I', str(REPO / 'deploy/scripts/k6-capacity-profile.py'),
                'secondary-check', str(revision), str(fixture.actor.state), str(REPO), str(fixture.root)],
                capture_output=True, text=True, timeout=15)
            self.assertNotEqual(result.returncode, 0)
            self.assertNotIn('Traceback', result.stderr)
            self.assertRegex(result.stderr, r'^(SECONDARY_CHECKPOINT_INVALID|CAPACITY_PROFILE_REJECTED)\n$')
        fixture.actor.path.write_bytes(original)
        if os.name == 'posix':
            alias = self.root / 'alias'
            alias.symlink_to(self.root, target_is_directory=True)
            with self.assertRaisesRegex(ValueError, 'SECONDARY_CHECKPOINT_PATH_REJECTED'):
                policy['check_secondary_files'](revision, fixture.actor.state, REPO, alias / 'app')
            alias.unlink()
            fixture.actor.path.chmod(0o644)
            with self.assertRaisesRegex(ValueError, 'SECONDARY_CHECKPOINT_PATH_REJECTED'):
                check()
            fixture.actor.path.chmod(0o600)
            fixture.actor.path.unlink()
            outside = self.root / 'external-checkpoint.json'
            outside.write_bytes(original)
            fixture.actor.path.symlink_to(outside)
            with self.assertRaisesRegex(ValueError, 'SECONDARY_CHECKPOINT_PATH_REJECTED'):
                check()

    def test_failed_ssh_preflight_cannot_change_any_node_or_workload(self):
        fixture = ClusterFixture(self)
        fixture.fail_inspect = 'ft197'
        with self.assertRaisesRegex(ValueError, 'SSH_TIMEOUT_FIXTURE'):
            fixture.actor.apply()
        self.assertEqual(fixture.nodes, fixture.before_nodes)
        self.assertEqual(fixture.workloads, fixture.before_workloads)
        self.assertFalse(fixture.helper_before)
        self.assertEqual(fixture.pointer.read_text(), '1790000000-aaaaaaaaaaaa-1\n')

    def test_kubelet_driver_guard_precedes_all_mutations(self):
        fixture = ClusterFixture(self)
        fixture.configs['ft205']['cgroupDriver'] = 'cgroupfs'
        with self.assertRaisesRegex(ValueError, 'RESERVATION_DRIFT'):
            fixture.actor.apply()
        self.assertEqual(fixture.nodes, fixture.before_nodes)
        self.assertEqual(fixture.workloads, fixture.before_workloads)
        self.assertFalse(fixture.helper_before)

    def test_preflight_snapshot_rejects_later_template_drift_before_node_apply(self):
        fixture = ClusterFixture(self)
        fixture.actor.preflight()
        fixture.workloads['event-service']['spec']['template']['spec']['containers'][0]['image'] = 'concurrent-image'
        with self.assertRaisesRegex(ValueError, 'WORKLOAD_DRIFT'):
            fixture.actor.apply()
        self.assertEqual(fixture.nodes, fixture.before_nodes)
        self.assertEqual(fixture.workloads['event-service']['spec']['template']['spec']['containers'][0]['image'], 'concurrent-image')
        self.assertFalse(fixture.helper_before)

    def test_hpa_drift_is_rejected_before_any_node_mutation(self):
        fixture = ClusterFixture(self)
        fixture.actor.preflight()
        fixture.hpas['event-service']['spec']['maxReplicas'] = 5
        mock.patch.object(self.module['time'], 'sleep', return_value=None).start()
        with self.assertRaisesRegex(ValueError, 'HPA_DRIFT'):
            fixture.actor.apply()
        self.assertEqual(fixture.nodes, fixture.before_nodes)
        self.assertFalse(fixture.helper_before)

    def test_existing_bad_hpa_cannot_be_snapshotted_as_an_approved_profile(self):
        fixture = ClusterFixture(self)
        fixture.hpas['event-service']['spec']['maxReplicas'] = 5
        mock.patch.object(self.module['time'], 'sleep', return_value=None).start()
        with self.assertRaisesRegex(ValueError, 'HPA_DRIFT'):
            fixture.actor.apply()
        self.assertEqual(fixture.nodes, fixture.before_nodes)
        self.assertFalse(fixture.helper_before)

    def test_replica_drift_after_snapshot_is_rejected_before_node_apply(self):
        fixture = ClusterFixture(self)
        fixture.actor.preflight()
        fixture.workloads['event-service']['spec']['replicas'] = 5
        mock.patch.object(self.module['time'], 'sleep', return_value=None).start()
        with self.assertRaisesRegex(ValueError, 'WORKLOAD_DRIFT'):
            fixture.actor.apply()
        self.assertEqual(fixture.nodes, fixture.before_nodes)
        self.assertFalse(fixture.helper_before)

    def test_asynchronous_node_api_budget_is_awaited_without_another_restart(self):
        fixture = ClusterFixture(self)
        fixture.api_lag_reads = 2
        mock.patch.object(self.module['time'], 'sleep', return_value=None).start()
        fixture.actor.apply()
        self.assertEqual(fixture.actor.saved['phase'], 'active')
        self.assertEqual(len(fixture.helper_before), 4)

    def test_wrong_live_api_budget_rolls_back_without_eligibility(self):
        fixture = ClusterFixture(self)
        fixture.bad_api_budget = True
        mock.patch.object(self.module['time'], 'sleep', return_value=None).start()
        with self.assertRaisesRegex(ValueError, 'APPLY_FAILED_ROLLED_BACK'):
            fixture.actor.apply()
        self.assertEqual(fixture.nodes, fixture.before_nodes)
        self.assertEqual(fixture.workloads, fixture.before_workloads)
        self.assertEqual(fixture.actor.saved['phase'], 'rolled-back')

    def test_active_checkpoint_survives_json_reload_with_existing_oom_history(self):
        fixture = ClusterFixture(self)
        mock.patch.object(self.module['time'], 'sleep', return_value=None).start()
        fixture.actor.apply()
        reloaded = self.module['Activation'](fixture.inventory, REPO, fixture.root, SCRIPT)
        reloaded.apply()
        self.assertEqual(reloaded.saved['phase'], 'active')
        self.assertEqual(fixture.pointer.read_text(), '1790000000-aaaaaaaaaaaa-1\n')

    def test_frozen_bundle_tampering_is_rejected_before_any_runtime_change(self):
        fixture = ClusterFixture(self)
        fixture.actor.preflight()
        (fixture.actor.root / 'bundle/deploy/scripts/datastore-pod-budget.py').write_text('tampered')
        with self.assertRaisesRegex(ValueError, 'BUNDLE'):
            self.module['Activation'](fixture.inventory, REPO, fixture.root, SCRIPT)
        self.assertEqual(fixture.nodes, fixture.before_nodes)
        self.assertEqual(fixture.workloads, fixture.before_workloads)

    def test_remote_rollback_can_restore_quota_without_a_backend_tcp_precondition(self):
        fixture = ClusterFixture(self)
        fixture.actor.preflight()
        fixture.actor.remote('ft176', 'apply')
        original = fixture.command
        def backend_down(args, input_text=None):
            if args[0] == 'ssh':
                payload = ast.literal_eval(input_text.splitlines()[0].split(' = ', 1)[1])
                if payload['action'] == 'rollback' and payload['backendEndpoints']:
                    raise ValueError('BACKEND_PROBE_UNAVAILABLE')
            return original(args, input_text)
        self.module['command'] = backend_down
        self.assertTrue(fixture.actor.remote('ft176', 'rollback')['rolledBack'])

    def test_failed_rollout_restores_labels_workloads_budgets_not_pointers(self):
        fixture = ClusterFixture(self)
        fixture.fail_rollout = 'event-service'
        mock.patch.object(self.module['time'], 'sleep', return_value=None).start()
        with self.assertRaisesRegex(ValueError, 'APPLY_FAILED_ROLLED_BACK'):
            fixture.actor.apply()
        self.assertEqual(fixture.actor.saved['phase'], 'rolled-back')
        self.assertEqual(fixture.nodes, fixture.before_nodes)
        self.assertEqual(fixture.workloads, fixture.before_workloads)
        self.assertEqual(fixture.pointer.read_text(), '1790000000-aaaaaaaaaaaa-1\n')
        self.assertFalse(list(fixture.actor.root.glob('*.patch.json')))

    @unittest.skipUnless(sys.platform == 'linux', 'requires real POSIX flock and bash')
    def test_script_waits_for_existing_deploy_lock_before_any_state_write(self):
        import fcntl
        state = self.root / 'app/state/k8s'
        state.mkdir(parents=True)
        with (state / 'deploy.lock').open('a') as lock:
            fcntl.flock(lock, fcntl.LOCK_EX)
            child = subprocess.Popen(['bash', str(SCRIPT), 'preflight', str(self.root / 'missing-inventory'),
                                      str(REPO), str(self.root / 'app')], stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True)
            self.addCleanup(lambda: child.kill() if child.poll() is None else None)
            with self.assertRaises(subprocess.TimeoutExpired):
                child.communicate(timeout=0.5)
            self.assertFalse((self.root / 'app/operations').exists())
            fcntl.flock(lock, fcntl.LOCK_UN)
        out, err = child.communicate(timeout=10)
        self.assertNotEqual(child.returncode, 0)
        self.assertIn('SECONDARY_ACTIVATION_REJECTED', err)
        self.assertNotIn('Traceback', out + err)
        self.assertFalse((self.root / 'app/operations').exists())


if __name__ == '__main__':
    unittest.main()
