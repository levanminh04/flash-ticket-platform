"""Offline executable profile/epoch contracts; never contacts a cluster or provider."""
import base64
import copy
import importlib.util
import json
from pathlib import Path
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
        workload.write_text(json.dumps(document))
        if service in ('booking-service', 'event-service', 'payment-service', 'ticket-service'):
            values = {'PG_RW_HOST': '10.100.1.11', 'PG_RO_HOST': '10.80.1.147',
                      'PG_DB': 'fixture', 'PG_USER': 'fixture', 'PG_PASSWORD': 'fixture-not-secret'}
            pools = {'booking-service': (10, 4), 'event-service': (2, 4),
                     'payment-service': (8, 2), 'ticket-service': (6, 2)}[service]
            values.update(PG_WRITE_POOL_SIZE=str(pools[0]), PG_READ_POOL_SIZE=str(pools[1]))
            (root / 'secret-env.json').write_text(json.dumps({'data': {
                key: base64.b64encode(value.encode()).decode() for key, value in values.items()}}))
        return root

    def test_total_budget_and_fixed_targets(self):
        profile = self.profile.load_profile(REPO)
        targets = profile['targets']
        self.assertEqual(sum(t['replicas'] for t in targets.values()), 23)
        self.assertEqual(sum(t['replicas'] * t['cpuMilli'] for t in targets.values()), 8225)
        self.assertEqual(sum(t['replicas'] * t['memoryRequestMi'] for t in targets.values()), 12320)
        self.assertEqual(sum(t['replicas'] * t['memoryLimitMi'] for t in targets.values()), 23488)
        self.assertEqual(sum(t['replicas'] * t.get('writerMax', 0) for t in targets.values()), 110)
        self.assertEqual(sum(t['replicas'] * t.get('readerMax', 0) for t in targets.values()), 44)

    def test_render_preserves_security_and_restricts_placement(self):
        root = self.revision('booking-service')
        before = json.loads((root / 'deployment.json').read_text())
        self.profile.render_revision(root, REPO, self.state, 'booking-service', self.sha, 'final')
        after = json.loads((root / 'deployment.json').read_text())
        self.assertEqual(after['spec']['replicas'], 4)
        pod = after['spec']['template']['spec']
        self.assertEqual(pod['nodeSelector'], {'flash-ticket/role': 'application'})
        self.assertNotIn('nodeName', pod)
        self.assertEqual(pod['containers'][0]['readinessProbe'], before['spec']['template']['spec']['containers'][0]['readinessProbe'])
        self.assertEqual(pod['containers'][0]['resources'], {'requests': {'cpu': '600m', 'memory': '768Mi'}, 'limits': {'memory': '1536Mi'}})
        hpa = json.loads((root / 'hpa.json').read_text())['spec']
        self.assertEqual((hpa['minReplicas'], hpa['maxReplicas']), (4, 4))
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
                self.assertEqual((hpa['minReplicas'], hpa['maxReplicas']), (bounds[0], bounds[0]), service)

    def test_deployments_roll_out_in_parallel_without_anti_affinity(self):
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
                        self.assertEqual(actual['spec']['strategy'], {'type': 'RollingUpdate', 'rollingUpdate': {'maxUnavailable': 0, 'maxSurge': '100%'}})
                        self.assertNotIn('podAntiAffinity', actual['spec']['template']['spec'].get('affinity', {}))
                        self.assertEqual(actual['spec']['template']['spec']['affinity']['podAffinity'], {'preferredDuringSchedulingIgnoredDuringExecution': []})
                    for child in root.iterdir():
                        child.unlink()
                    root.rmdir()
                    root.parent.rmdir()

    def test_deployment_manifests_use_parallel_policy(self):
        for service in self.profile.LIMITS:
            path = REPO / 'deploy/k8s' / service / 'deployment.yaml'
            if not path.exists() or service == 'keycloak':
                continue
            document = yaml.safe_load(path.read_text(encoding='utf-8'))
            self.assertEqual(document['spec']['strategy'], {'type': 'RollingUpdate', 'rollingUpdate': {'maxUnavailable': 0, 'maxSurge': '100%'}}, service)
            self.assertNotIn('podAntiAffinity', document['spec']['template']['spec'].get('affinity', {}), service)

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

    def test_gateway_removes_only_four_limiters_and_keeps_existing_json(self):
        root = self.revision('api-gateway')
        config = json.loads((root / 'configmap.json').read_text())
        original = json.loads(config['data']['SPRING_APPLICATION_JSON'])
        self.profile.render_revision(root, REPO, self.state, 'api-gateway', self.sha, 'final')
        actual = json.loads(json.loads((root / 'configmap.json').read_text())['data']['SPRING_APPLICATION_JSON'])
        self.assertEqual(actual['eureka'], original['eureka'])
        self.assertEqual(actual['server'], original['server'])
        baseline = yaml.safe_load((REPO / 'infrastructure/api-gateway/src/main/resources/application.yaml').read_text(encoding='utf-8'))['spring']['cloud']['gateway']['server']['webflux']['routes']
        expected = copy.deepcopy(baseline)
        for route in expected:
            if route['id'] in ('event', 'booking', 'payment', 'ticket'):
                route['filters'] = [f for f in route['filters'] if not isinstance(f, dict) or f.get('name') != 'RequestRateLimiter']
        gateway = actual['spring']['cloud']['gateway']['server']['webflux']
        self.assertEqual(gateway['routes'], expected)
        self.assertEqual(gateway['httpclient']['pool'], {'type': 'fixed', 'max-connections': 128, 'acquire-timeout': 2000})


if __name__ == '__main__':
    unittest.main()
