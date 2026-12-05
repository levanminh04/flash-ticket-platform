"""Offline executable profile/epoch contracts; never contacts a cluster or provider."""
import base64
import copy
import importlib.util
import json
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest

import yaml

REPO = Path(__file__).resolve().parents[2]
HELPER = REPO / 'deploy/scripts/k6-capacity-profile.py'


class CapacityProfileTests(unittest.TestCase):
    def setUp(self):
        spec = importlib.util.spec_from_file_location('capacity_profile', HELPER)
        self.profile = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(self.profile)
        self.directory = tempfile.TemporaryDirectory()
        self.addCleanup(self.directory.cleanup)
        self.state = Path(self.directory.name) / 'state'
        self.state.mkdir()
        (self.state / 'capacity-profile.env').write_text('K8S_CAPACITY_PROFILE=k6-full-flow\n')
        self.epoch = {'epoch': 'target-fixture', 'phase': 'destination-started',
                      'endpoints': {'PG_RW_HOST': '10.100.1.11', 'PG_RO_HOST': '10.80.1.147'}}
        (self.state / 'datastore-epoch.json').write_text(json.dumps(self.epoch))
        self.sha = 'a' * 40

    def revision(self, service):
        root = Path(self.directory.name) / service / '1234-aaaaaaaaaaaa-1'
        root.mkdir(parents=True)
        for resource in ('deployment', 'statefulset', 'configmap', 'hpa', 'pdb', 'service'):
            source = REPO / 'deploy/k8s' / service / (resource + '.yaml')
            if source.is_file():
                (root / (resource + '.json')).write_text(json.dumps(yaml.safe_load(source.read_text(encoding='utf-8'))))
        image = 'ghcr.io/levanminh04/flash-ticket-platform/' + service + '@sha256:' + 'b' * 64
        (root / 'image').write_text(image)
        workload = root / ('statefulset.json' if (root / 'statefulset.json').exists() else 'deployment.json')
        document = json.loads(workload.read_text())
        document['spec']['template']['spec']['containers'][0]['image'] = image
        # Fixture này chỉ kiểm renderer legacy; native YAML được kiểm trực tiếp ở test_native_*.
        if document['spec']['template']['spec'].get('tolerations'):
            pod = document['spec']['template']['spec']
            pod['nodeSelector'] = {'flash-ticket/role': 'application'}
            pod.pop('tolerations', None)
            affinity = pod.get('affinity', {})
            affinity.pop('nodeAffinity', None)
            affinity.pop('podAntiAffinity', None)
            if not affinity:
                pod.pop('affinity', None)
        workload.write_text(json.dumps(document))
        if service in ('booking-service', 'event-service', 'payment-service', 'ticket-service'):
            values = {'PG_RW_HOST': '10.100.1.11', 'PG_RO_HOST': '10.80.1.147',
                      'PG_DB': 'fixture', 'PG_USER': 'fixture', 'PG_PASSWORD': 'fixture-not-secret'}
            pools = {'booking-service': (6, 2), 'event-service': (2, 4),
                     'payment-service': (8, 2), 'ticket-service': (6, 2)}[service]
            values.update(PG_WRITE_POOL_SIZE=str(pools[0]), PG_READ_POOL_SIZE=str(pools[1]))
            (root / 'secret-env.json').write_text(json.dumps({'data': {
                key: base64.b64encode(value.encode()).decode() for key, value in values.items()}}))
        return root

    def test_total_budget_and_adaptive_booking_targets(self):
        targets = self.profile.load_profile(REPO)['targets']
        for booking_count, expected in ((2, (21, 7025, 10784, 20416, 82, 32)),
                                        (7, (26, 10025, 14624, 28096, 112, 42))):
            selected = copy.deepcopy(targets)
            selected['booking-service']['replicas'] = booking_count
            actual = (sum(t['replicas'] for t in selected.values()),
                      *(sum(t['replicas'] * t.get(field, 0) for t in selected.values())
                        for field in ('cpuMilli', 'memoryRequestMi', 'memoryLimitMi', 'writerMax', 'readerMax')))
            self.assertEqual(actual, expected)
        self.assertEqual(targets['booking-service']['replicas'], 2)
        self.assertEqual(targets['booking-service']['minReplicas'], 2)
        self.assertEqual(targets['booking-service']['maxReplicas'], 7)

    def test_render_preserves_security_and_restricts_placement(self):
        root = self.revision('booking-service')
        before = json.loads((root / 'deployment.json').read_text())
        self.profile.render_revision(root, REPO, self.state, 'booking-service', self.sha, 'final')
        after = json.loads((root / 'deployment.json').read_text())
        self.assertEqual(after['spec']['replicas'], 2)
        pod = after['spec']['template']['spec']
        self.assertEqual(pod['nodeSelector'], {'flash-ticket/role': 'application'})
        self.assertNotIn('nodeName', pod)
        self.assertEqual(pod['containers'][0]['readinessProbe'], before['spec']['template']['spec']['containers'][0]['readinessProbe'])
        self.assertEqual(pod['containers'][0]['resources'], {'requests': {'cpu': '600m', 'memory': '768Mi'}, 'limits': {'memory': '1536Mi'}})
        hpa = json.loads((root / 'hpa.json').read_text())['spec']
        self.assertEqual((hpa['minReplicas'], hpa['maxReplicas']), (2, 7))
        self.profile.check_revision_epoch(root, self.state)

    def test_all_services_render_reviewed_counts_without_topology_change(self):
        for service, bounds in self.profile.LIMITS.items():
            root = self.revision(service)
            workload_path = root / ('statefulset.json' if (root / 'statefulset.json').exists() else 'deployment.json')
            before = json.loads(workload_path.read_text())
            self.profile.render_revision(root, REPO, self.state, service, self.sha, 'final')
            after = json.loads(workload_path.read_text())
            self.assertEqual(after['kind'], before['kind'], service)
            self.assertEqual(after['spec']['replicas'], bounds[0], service)
            self.assertEqual(after['spec'].get('strategy'), before['spec'].get('strategy'), service)
            self.assertEqual(after['spec'].get('updateStrategy'), before['spec'].get('updateStrategy'), service)
            if service == 'discovery-server':
                self.assertEqual(after['kind'], 'StatefulSet')
            if (root / 'hpa.json').exists():
                hpa = json.loads((root / 'hpa.json').read_text())['spec']
                self.assertEqual((hpa['minReplicas'], hpa['maxReplicas']),
                                 (2, 7) if service == 'booking-service' else (bounds[0], bounds[0]), service)

    def test_deployments_roll_out_with_bounded_capacity(self):
        for service in self.profile.LIMITS:
            for selection in ('baseline', 'k6-full-flow'):
                with self.subTest(service=service, selection=selection):
                    (self.state / 'capacity-profile.env').write_text('K8S_CAPACITY_PROFILE=' + selection + '\n')
                    root = self.revision(service)
                    path = root / 'deployment.json'
                    if path.exists() and service != 'keycloak':
                        document = json.loads(path.read_text())
                        document['spec']['strategy'] = {'type': 'RollingUpdate', 'rollingUpdate': {'maxUnavailable': 0, 'maxSurge': 1}}
                        document['spec']['template']['spec'].setdefault('affinity', {})['podAntiAffinity'] = {'requiredDuringSchedulingIgnoredDuringExecution': [{
                            'labelSelector': {'matchLabels': {'app.kubernetes.io/name': service}},
                            'namespaces': ['flash-ticket'], 'topologyKey': 'kubernetes.io/hostname'}]}
                        document['spec']['template']['spec']['affinity']['podAffinity'] = {'preferredDuringSchedulingIgnoredDuringExecution': []}
                        path.write_text(json.dumps(document))
                        self.profile.render_revision(root, REPO, self.state, service, self.sha, 'final')
                        actual = json.loads(path.read_text())
                        expected_update = {'maxUnavailable': 0, 'maxSurge': '100%'} if service in ('frontend', 'assistant-service') else {'maxUnavailable': 1, 'maxSurge': 0}
                        self.assertEqual(actual['spec']['strategy'], {'type': 'RollingUpdate', 'rollingUpdate': expected_update})
                        self.assertNotIn('podAntiAffinity', actual['spec']['template']['spec'].get('affinity', {}))
                        self.assertEqual(actual['spec']['template']['spec']['affinity']['podAffinity'], {'preferredDuringSchedulingIgnoredDuringExecution': []})
                    for child in root.iterdir():
                        child.unlink()
                    root.rmdir()
                    root.parent.rmdir()

    def test_native_workloads_can_use_datastore_nodes_and_prefer_application(self):
        services = json.loads((REPO / '.github/services.json').read_text(encoding='utf-8'))['services']
        for service in (entry['name'] for entry in services if entry['runtime'] == 'k8s'):
            with self.subTest(service=service):
                directory = REPO / 'deploy/k8s' / service
                kind = 'statefulset' if service == 'discovery-server' else 'deployment'
                document = yaml.safe_load((directory / (kind + '.yaml')).read_text(encoding='utf-8'))
                if kind == 'deployment' and service not in ('keycloak', 'frontend'):
                    bounded = service in ('api-gateway', 'booking-service', 'payment-service',
                                          'ticket-service', 'event-service', 'user-service')
                    self.assertEqual(document['spec']['strategy'], {'type': 'RollingUpdate',
                        'rollingUpdate': {'maxUnavailable': 1, 'maxSurge': 0} if bounded else
                                         {'maxUnavailable': 0, 'maxSurge': '100%'}})
                pod = document['spec']['template']['spec']
                self.assertNotIn('nodeSelector', pod)
                self.assertNotIn('podAntiAffinity', pod['affinity'])
                node = pod['affinity']['nodeAffinity']
                self.assertEqual(node['requiredDuringSchedulingIgnoredDuringExecution']['nodeSelectorTerms'], [
                    {'matchExpressions': [{'key': 'flash-ticket/role', 'operator': 'In', 'values': ['application']}]},
                    {'matchExpressions': [{'key': 'flash-ticket.io/datastore-slot', 'operator': 'In',
                                           'values': ['ft176', 'ft197', 'ft205', 'ft254']}]}])
                if service in ('api-gateway', 'booking-service', 'payment-service',
                               'ticket-service', 'event-service', 'user-service'):
                    self.assertNotIn('preferredDuringSchedulingIgnoredDuringExecution', node)
                    spread = pod['topologySpreadConstraints'][0]
                    policy = 'ScheduleAnyway' if service in ('api-gateway', 'booking-service',
                                                             'payment-service', 'ticket-service') else 'DoNotSchedule'
                    self.assertEqual(spread['whenUnsatisfiable'], policy)
                    self.assertEqual(spread['maxSkew'], 1)
                    self.assertEqual(spread['matchLabelKeys'], ['pod-template-hash'])
                    self.assertEqual(spread['nodeTaintsPolicy'], 'Honor')
                else:
                    self.assertEqual(node['preferredDuringSchedulingIgnoredDuringExecution'], [
                        {'weight': 100, 'preference': {'matchExpressions': [
                            {'key': 'flash-ticket/role', 'operator': 'In', 'values': ['application']}]}}])
                self.assertEqual(pod['tolerations'], [{'key': 'flash-ticket.io/dedicated', 'operator': 'Equal',
                                                     'value': 'datastore', 'effect': 'NoSchedule'}])

    def test_renderer_rejects_unapproved_rollout_policy(self):
        root = self.revision('booking-service')
        path = root / 'deployment.json'
        original = path.read_text()
        for strategy in ({'type': 'Recreate'}, {'type': 'RollingUpdate', 'rollingUpdate': {'maxUnavailable': 1, 'maxSurge': '100%'}}):
            document = json.loads(original)
            document['spec']['strategy'] = strategy
            path.write_text(json.dumps(document))
            with self.assertRaisesRegex(ValueError, 'CAPACITY_ROLLOUT_POLICY'):
                self.profile.render_revision(root, REPO, self.state, 'booking-service', self.sha, 'final')

    def test_oversized_or_nonpositive_pool_is_rejected(self):
        for invalid in ('0', '-1', '11', '1.5'):
            root = self.revision('booking-service')
            document = json.loads((root / 'secret-env.json').read_text())
            document['data']['PG_WRITE_POOL_SIZE'] = base64.b64encode(invalid.encode()).decode()
            (root / 'secret-env.json').write_text(json.dumps(document))
            with self.assertRaisesRegex(ValueError, 'CAPACITY_POOL'):
                self.profile.render_revision(root, REPO, self.state, 'booking-service', self.sha, 'final')
            for child in root.iterdir():
                child.unlink()
            root.rmdir()
            root.parent.rmdir()

    def test_pool_cli_reports_expected_key_without_disclosing_values_or_writing(self):
        root = self.revision('booking-service')
        secret = root / 'secret-env.json'
        document = json.loads(secret.read_text())
        for key, expected, incoming in (('PG_WRITE_POOL_SIZE', 6, '10'), ('PG_READ_POOL_SIZE', 2, '4'),
                ('PG_WRITE_POOL_SIZE', 6, 'fixture-sensitive-pool'), ('PG_READ_POOL_SIZE', 2, 'fixture-sensitive-pool')):
            changed = copy.deepcopy(document)
            changed['data'][key] = base64.b64encode(incoming.encode()).decode()
            secret.write_text(json.dumps(changed))
            before = {file.name: file.read_bytes() for file in root.iterdir()}
            result = subprocess.run([sys.executable, '-I', str(HELPER), 'render', str(root),
                str(self.state), str(REPO), 'booking-service', self.sha, 'final'],
                capture_output=True, text=True, timeout=15)
            self.assertNotEqual(result.returncode, 0)
            self.assertIn('CAPACITY_POOL_EXPECTED_TARGET service=booking-service key=' + key + ' expected=' + str(expected), result.stderr)
            self.assertNotIn('fixture-sensitive', result.stdout + result.stderr)
            self.assertNotIn('fixture-not-secret', result.stdout + result.stderr)
            self.assertEqual({file.name: file.read_bytes() for file in root.iterdir()}, before)

    def test_unknown_selection_and_pinning_fail_closed(self):
        (self.state / 'capacity-profile.env').write_text('K8S_CAPACITY_PROFILE=unlimited\n')
        with self.assertRaisesRegex(ValueError, 'CAPACITY_PROFILE'):
            self.profile.selection(self.state)
        (self.state / 'capacity-profile.env').write_text('K8S_CAPACITY_PROFILE=k6-full-flow\n')
        root = self.revision('booking-service')
        document = json.loads((root / 'deployment.json').read_text())
        document['spec']['template']['spec']['nodeSelector'] = {'kubernetes.io/hostname': 'ft12'}
        (root / 'deployment.json').write_text(json.dumps(document))
        with self.assertRaisesRegex(ValueError, 'CAPACITY_NODE_PINNING'):
            self.profile.render_revision(root, REPO, self.state, 'booking-service', self.sha, 'final')

    def test_bootstrap_requires_bound_maintenance_operation(self):
        root = self.revision('payment-service')
        with self.assertRaisesRegex(ValueError, 'CAPACITY_BOOTSTRAP'):
            self.profile.render_revision(root, REPO, self.state, 'payment-service', self.sha, 'bootstrap')
        (self.state.parent / 'maintenance').touch()
        operation = {'sha': self.sha, 'epoch': 'target-fixture', 'services': ['payment-service'], 'phase': 'active'}
        for key, wrong in (('sha', 'b' * 40), ('epoch', 'old-fixture'), ('services', ['ticket-service']), ('phase', 'completed')):
            (self.state / 'maintenance-operation.json').write_text(json.dumps({**operation, key: wrong}))
            before = {path.name: path.read_bytes() for path in root.iterdir()}
            with self.assertRaisesRegex(ValueError, 'CAPACITY_BOOTSTRAP_OPERATION_MISMATCH'):
                self.profile.render_revision(root, REPO, self.state, 'payment-service', self.sha, 'bootstrap')
            self.assertEqual(before, {path.name: path.read_bytes() for path in root.iterdir()})
        (self.state / 'maintenance-operation.json').write_text(json.dumps(operation))
        self.profile.render_revision(root, REPO, self.state, 'payment-service', self.sha, 'bootstrap')
        hpa = json.loads((root / 'hpa.json').read_text())['spec']
        self.assertEqual((hpa['minReplicas'], hpa['maxReplicas']), (1, 1))
        self.profile.render_revision(root, REPO, self.state, 'payment-service', self.sha, 'final')
        hpa = json.loads((root / 'hpa.json').read_text())['spec']
        self.assertEqual((hpa['minReplicas'], hpa['maxReplicas']), (3, 3))

    def test_epoch_guard_rejects_stale_and_allows_current(self):
        root = self.revision('event-service')
        with self.assertRaisesRegex(ValueError, 'DATASTORE_EPOCH_MISMATCH'):
            self.profile.check_revision_epoch(root, self.state)
        self.profile.render_revision(root, REPO, self.state, 'event-service', self.sha, 'final')
        self.profile.check_revision_epoch(root, self.state)
        self.epoch['epoch'] = 'next-fixture'
        (self.state / 'datastore-epoch.json').write_text(json.dumps(self.epoch))
        with self.assertRaisesRegex(ValueError, 'DATASTORE_EPOCH_MISMATCH'):
            self.profile.check_revision_epoch(root, self.state)

    def test_sql_endpoint_missing_from_revision_is_rejected(self):
        root = self.revision('payment-service')
        document = json.loads((root / 'secret-env.json').read_text())
        document['data'].pop('PG_RO_HOST')
        (root / 'secret-env.json').write_text(json.dumps(document))
        with self.assertRaisesRegex(ValueError, 'DATASTORE_ENDPOINT_EPOCH_MISMATCH'):
            self.profile.render_revision(root, REPO, self.state, 'payment-service', self.sha, 'final')

    def test_secondary_services_prefer_limited_pool_without_changing_requests(self):
        for service, cpu, memory, limit in (('assistant-service', '200m', '512Mi', '768Mi'),
                                           ('user-service', '100m', '384Mi', '768Mi'),
                                           ('event-service', '350m', '512Mi', '1024Mi')):
            root = self.revision(service)
            self.profile.render_revision(root, REPO, self.state, service, self.sha, 'final')
            pod = json.loads((root / 'deployment.json').read_text())['spec']['template']['spec']
            self.assertEqual(pod['nodeSelector'], {'flash-ticket.io/secondary-eligible': 'true'})
            self.assertEqual(pod['tolerations'], [{'key': 'flash-ticket.io/dedicated', 'operator': 'Equal',
                                                 'value': 'datastore', 'effect': 'NoSchedule'}])
            self.assertEqual(pod['affinity']['nodeAffinity'], {
                'preferredDuringSchedulingIgnoredDuringExecution': [{
                    'weight': 100, 'preference': {'matchExpressions': [{
                        'key': 'flash-ticket.io/secondary-pool', 'operator': 'In', 'values': ['limited']}]} }]})
            self.assertEqual(pod['containers'][0]['resources'], {
                'requests': {'cpu': cpu, 'memory': memory}, 'limits': {'memory': limit}})

    def test_secondary_manifest_rerender_preserves_identity_and_runtime_contracts(self):
        for service in ('assistant-service', 'user-service', 'event-service'):
            with self.subTest(service=service):
                root = self.revision(service)
                path = root / 'deployment.json'
                before = json.loads(path.read_text())
                self.profile.render_revision(root, REPO, self.state, service, self.sha, 'final')
                rendered = json.loads(path.read_text())
                before_pod = before['spec']['template']['spec']
                rendered_pod = rendered['spec']['template']['spec']
                self.assertEqual(rendered['metadata'], before['metadata'])
                self.assertEqual(rendered['spec']['selector'], before['spec']['selector'])
                self.assertEqual(rendered['spec']['strategy'], before['spec']['strategy'])
                expected_container = copy.deepcopy(before_pod['containers'][0])
                expected_container.pop('resources')
                actual_container = copy.deepcopy(rendered_pod['containers'][0])
                actual_container.pop('resources')
                self.assertEqual(actual_container, expected_container)
                for key in ('securityContext', 'automountServiceAccountToken', 'terminationGracePeriodSeconds'):
                    self.assertEqual(rendered_pod[key], before_pod[key])
                self.assertEqual(rendered_pod.get('topologySpreadConstraints'), before_pod.get('topologySpreadConstraints'))
                artifacts = {file.name: file.read_bytes() for file in root.iterdir()}
                self.profile.render_revision(root, REPO, self.state, service, self.sha, 'final')
                self.assertEqual({file.name: file.read_bytes() for file in root.iterdir()}, artifacts)

    def test_secondary_policy_does_not_change_baseline_manifests(self):
        (self.state / 'capacity-profile.env').write_text('K8S_CAPACITY_PROFILE=baseline\n')
        for service in ('assistant-service', 'user-service', 'event-service'):
            with self.subTest(service=service):
                root = self.revision(service)
                path = root / 'deployment.json'
                before = json.loads(path.read_text())
                self.profile.render_revision(root, REPO, self.state, service, self.sha, 'final')
                self.assertEqual(json.loads(path.read_text()), before)
                metadata = json.loads((root / 'capacity-profile.json').read_text())
                self.assertEqual(metadata['name'], 'baseline')
                self.assertNotIn('placementMode', metadata)

    def test_main_services_do_not_acquire_datastore_toleration(self):
        for service in ('booking-service', 'payment-service', 'ticket-service', 'api-gateway'):
            root = self.revision(service)
            self.profile.render_revision(root, REPO, self.state, service, self.sha, 'final')
            pod = json.loads((root / 'deployment.json').read_text())['spec']['template']['spec']
            self.assertEqual(pod['nodeSelector'], {'flash-ticket/role': 'application'})
            self.assertFalse(pod.get('tolerations'))
            self.assertFalse(pod.get('affinity', {}).get('nodeAffinity'))

    def test_wildcard_toleration_is_rejected_before_render_write(self):
        root = self.revision('event-service')
        path = root / 'deployment.json'
        document = json.loads(path.read_text())
        document['spec']['template']['spec']['tolerations'] = [{'operator': 'Exists'}]
        path.write_text(json.dumps(document))
        before = path.read_bytes()
        with self.assertRaisesRegex(ValueError, 'CAPACITY_.*PLACEMENT'):
            self.profile.render_revision(root, REPO, self.state, 'event-service', self.sha, 'final')
        self.assertEqual(path.read_bytes(), before)

    def test_booking_bootstrap_stays_single_then_restores_adaptive_final(self):
        root = self.revision('booking-service')
        (self.state.parent / 'maintenance').touch()
        (self.state / 'maintenance-operation.json').write_text(json.dumps({
            'phase': 'active', 'sha': self.sha, 'epoch': 'target-fixture', 'services': ['booking-service']}))
        self.profile.render_revision(root, REPO, self.state, 'booking-service', self.sha, 'bootstrap')
        hpa = json.loads((root / 'hpa.json').read_text())['spec']
        self.assertEqual((hpa['minReplicas'], hpa['maxReplicas']), (1, 1))
        self.profile.render_revision(root, REPO, self.state, 'booking-service', self.sha, 'final')
        hpa = json.loads((root / 'hpa.json').read_text())['spec']
        self.assertEqual((hpa['minReplicas'], hpa['maxReplicas']), (2, 7))

    def test_capacity_contract_rejects_forged_adaptive_bounds(self):
        root = self.revision('booking-service')
        self.profile.render_revision(root, REPO, self.state, 'booking-service', self.sha, 'final')
        metadata = json.loads((root / 'capacity-profile.json').read_text())
        contract = self.profile.capacity_contract(metadata, 'booking-service')
        self.assertEqual((contract['minReplicas'], contract['maxReplicas']), (2, 7))
        self.assertEqual((contract['writerMax'], contract['readerMax']), (6, 2))
        for field, value in (('maxReplicas', 8), ('minReplicas', 1), ('writerMax', 10),
                             ('placementMode', 'secondary-preferred-v1'), ('version', True)):
            with self.subTest(field=field), self.assertRaises(ValueError):
                self.profile.capacity_contract({**metadata, field: value}, 'booking-service')

    def test_native_manifests_own_scaling_and_pool_configuration(self):
        expected = {
            'api-gateway': (6, 15, 70, '350m', '512Mi', '1024Mi', None),
            'booking-service': (12, 15, 60, '400m', '768Mi', '1536Mi', ('4', '2')),
            'payment-service': (12, 15, 70, '400m', '640Mi', '1024Mi', ('3', '2')),
            'ticket-service': (4, 4, 70, '400m', '512Mi', '1024Mi', ('6', '2')),
            'event-service': (4, 15, 70, '350m', '512Mi', '1024Mi', ('2', '4')),
            'user-service': (8, 8, 70, '100m', '384Mi', '768Mi', None),
            'assistant-service': (1, 2, 70, '200m', '512Mi', '768Mi', None),
        }
        for service, (minimum, maximum, cpu, request, memory, limit, pools) in expected.items():
            with self.subTest(service=service):
                directory = REPO / 'deploy/k8s' / service
                deployment = yaml.safe_load((directory / 'deployment.yaml').read_text(encoding='utf-8'))
                hpa = yaml.safe_load((directory / 'hpa.yaml').read_text(encoding='utf-8'))['spec']
                self.assertNotIn('replicas', deployment['spec'])
                self.assertEqual((hpa['minReplicas'], hpa['maxReplicas']), (minimum, maximum))
                self.assertEqual(hpa['scaleTargetRef'], {'apiVersion': 'apps/v1', 'kind': 'Deployment', 'name': service})
                self.assertEqual(hpa['metrics'][0]['resource']['target']['averageUtilization'], cpu)
                container = deployment['spec']['template']['spec']['containers'][0]
                self.assertEqual(container['resources'], {'requests': {'cpu': request, 'memory': memory},
                                                         'limits': {'memory': limit}})
                config = yaml.safe_load((directory / 'configmap.yaml').read_text(encoding='utf-8'))['data']
                explicit = {entry['name']: entry for entry in container['env']}
                self.assertEqual(container['envFrom'], [{'secretRef': {'name': service + '-secret'}},
                                                       {'configMapRef': {'name': service + '-config'}}])
                for key in ('SPRING_APPLICATION_JSON', *(('PG_WRITE_POOL_SIZE', 'PG_READ_POOL_SIZE') if pools else ())):
                    if service == 'payment-service' and key == 'SPRING_APPLICATION_JSON':
                        self.assertIsNone(explicit[key]['value'])
                        self.assertEqual(explicit[key]['valueFrom'], {'secretKeyRef': {'name': 'payment-vnpay-load-smoke', 'key': key}})
                    else:
                        self.assertEqual(explicit[key]['valueFrom'], {'configMapKeyRef': {'name': service + '-config', 'key': key}})
                if pools:
                    self.assertEqual((config['PG_WRITE_POOL_SIZE'], config['PG_READ_POOL_SIZE']), pools)

    def test_native_secret_filters_unused_overrides_before_validation(self):
        workflow = yaml.safe_load((REPO / '.github/workflows/_deploy-service.yml').read_text(encoding='utf-8'))
        script = next(step['run'] for step in workflow['jobs']['deploy']['steps']
                      if "<<'NATIVE'" in step.get('run', ''))
        remote = script.split("<<'NATIVE'\n", 1)[1].split('\nNATIVE\n', 1)[0]
        # Chạy parser thật trước kubectl; không giả lập Secret API hoặc gọi cluster.
        validation = remote.split('if [[ $service != discovery-server && $service != frontend ]]; then\n', 1)[1]
        validation = validation.split('  kubectl -n "$namespace" create secret', 1)[0]
        self.assertFalse(any(line.lstrip().startswith(('kubectl ', 'ssh ')) for line in validation.splitlines()))
        runner = ('set -euo pipefail\nservice=$1; input=$2; app=$2; work=$2/work; mode=build-and-deploy\n'
                  'fail() { printf "DEPLOY_REJECTED %s\\n" "$1" >&2; exit 1; }\n' + validation)
        bash = 'C:/Program Files/Git/bin/bash.exe' if sys.platform == 'win32' else 'bash'
        for source in sorted((REPO / 'deploy/k8s/examples').glob('*.secret.env.example')):
            service = source.name.removesuffix('.secret.env.example')
            root = Path(self.directory.name) / service
            template = root / 'deploy/k8s/examples' / source.name
            template.parent.mkdir(parents=True)
            (root / 'work').mkdir()
            text = source.read_text(encoding='utf-8')
            required = [line for line in text.split('# Optional', 1)[0].splitlines()
                        if line and not line.startswith('#') and line.endswith('=')]
            canonical = ''.join(line + 'fixture$literal#value\n' for line in required)
            prefix = service.removesuffix('-service').upper().replace('-', '_')
            unused = ''.join(key + "='ignored$literal#value'\n" for key in (
                prefix + '_JAVA_OPTIONS', prefix + '_JAVA_OPTS', 'JAVA_TOOL_OPTIONS', 'JDK_JAVA_OPTIONS',
                'JAVA_OPTS', 'JAVA_OPTIONS', 'APP_DB_WRITE_JDBC_URL', 'SPRING_APPLICATION_JSON',
                'SPRING_CONFIG_LOCATION', 'SPRING_PROFILES_ACTIVE', 'SPRING_DATASOURCE_URL',
                'SPRING_JPA_HIBERNATE_DDL_AUTO', 'SPRING_JACKSON_DATE_FORMAT', 'KEYCLOAK_AUDIENCE'))
            first = required[0][:-1]
            cases = [
                ('canonical', canonical, text, None),
                ('unused-overrides', unused + canonical + unused, text, None),
                ('missing-required', unused + canonical.split('\n', 1)[1], text, 'MISSING_SECRET_KEY ' + first),
                ('duplicate-used', canonical + required[0] + 'other\n', text, 'ENV_KEY_REJECTED ' + first),
                ('override-in-template', canonical + 'JAVA_TOOL_OPTIONS=unused\n',
                 text + '\nJAVA_TOOL_OPTIONS=\n', 'ENV_KEY_REJECTED JAVA_TOOL_OPTIONS'),
            ]
            for name, content, template_text, error in cases:
                with self.subTest(service=service, case=name):
                    template.write_text(template_text, encoding='utf-8', newline='\n')
                    (root / 'candidate.env').write_text(content, encoding='utf-8', newline='\n')
                    result = subprocess.run([bash, '-s', '--', service, root.as_posix()],
                                            input=runner.encode(), capture_output=True, timeout=15)
                    output = (result.stdout + result.stderr).decode('utf-8', errors='replace')
                    self.assertNotIn('fixture$literal#value', output)
                    self.assertNotIn('ignored$literal#value', output)
                    if error:
                        self.assertEqual(result.returncode, 1, output)
                        self.assertEqual(output.strip(), 'DEPLOY_REJECTED ' + error)
                    else:
                        self.assertEqual(result.returncode, 0, output)
                        self.assertEqual((root / 'work/service.env').read_text(encoding='utf-8'), canonical)

    def test_native_hpa_uses_bounded_scale_up_and_stabilized_scale_down(self):
        for service in ('api-gateway', 'booking-service', 'payment-service', 'ticket-service',
                        'event-service', 'user-service', 'assistant-service'):
            with self.subTest(service=service):
                hpa = yaml.safe_load((REPO / 'deploy/k8s' / service / 'hpa.yaml').read_text(encoding='utf-8'))['spec']
                value, seconds = (2, 30) if service in ('api-gateway', 'booking-service') else (1, 60)
                self.assertEqual(hpa['behavior']['scaleUp'], {'stabilizationWindowSeconds': 0,
                    'policies': [{'type': 'Pods', 'value': value, 'periodSeconds': seconds}]})
                self.assertEqual(hpa['behavior']['scaleDown'], {'stabilizationWindowSeconds': 300,
                    'policies': [{'type': 'Pods', 'value': 1, 'periodSeconds': 60}]})

    def test_legacy_event_can_transition_back_from_reviewed_secondary_placement(self):
        root = self.revision('event-service')
        self.profile.render_revision(root, REPO, self.state, 'event-service', self.sha, 'final')
        pod = json.loads((root / 'deployment.json').read_text())['spec']['template']['spec']
        legacy = self.profile.capacity_contract({'name': 'k6-full-flow', 'version': 1,
            'service': 'event-service', 'phase': 'final', 'replicas': 4,
            'writerMax': 2, 'readerMax': 4}, 'event-service')
        self.profile.check_placement(pod, legacy, allow_previous=True)
        with self.assertRaises(ValueError):
            self.profile.check_placement(pod, legacy)
        pod['affinity']['nodeAffinity'] = {'requiredDuringSchedulingIgnoredDuringExecution': {'nodeSelectorTerms': []}}
        with self.assertRaises(ValueError):
            self.profile.check_placement(pod, legacy, allow_previous=True)

    def test_legacy_capacity_contract_keeps_fixed_snapshot(self):
        metadata = {'name': 'k6-full-flow', 'version': 1, 'service': 'booking-service',
                    'phase': 'final', 'replicas': 4, 'writerMax': 10, 'readerMax': 4,
                    'datastoreEpoch': 'target-fixture'}
        saved = copy.deepcopy(metadata)
        contract = self.profile.capacity_contract(metadata, 'booking-service')
        self.assertEqual((contract['minReplicas'], contract['maxReplicas']), (4, 4))
        self.assertEqual(contract['placement']['nodeSelector'], {'flash-ticket/role': 'application'})
        self.assertEqual(metadata, saved)

    def test_gateway_routes_match_without_rate_limiters_and_keep_existing_json(self):
        root = self.revision('api-gateway')
        config = json.loads((root / 'configmap.json').read_text())
        original = json.loads(config['data']['SPRING_APPLICATION_JSON'])
        self.profile.render_revision(root, REPO, self.state, 'api-gateway', self.sha, 'final')
        actual = json.loads(json.loads((root / 'configmap.json').read_text())['data']['SPRING_APPLICATION_JSON'])
        self.assertEqual(actual['eureka'], original['eureka'])
        self.assertEqual(actual['server'], original['server'])
        baseline = yaml.safe_load((REPO / 'infrastructure/api-gateway/src/main/resources/application.yaml').read_text(encoding='utf-8'))['spring']['cloud']['gateway']['server']['webflux']['routes']
        gateway = actual['spring']['cloud']['gateway']['server']['webflux']
        self.assertFalse(any(isinstance(f, dict) and f.get('name') == 'RequestRateLimiter'
                             for route in baseline for f in route.get('filters', [])))
        self.assertEqual(gateway['routes'], baseline)
        self.assertEqual(gateway['httpclient']['pool'], {'type': 'fixed', 'max-connections': 128, 'acquire-timeout': 2000})


if __name__ == '__main__':
    unittest.main()
