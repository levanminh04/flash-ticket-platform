"""Exercise the real deploy script with a fake Kubernetes API and disposable files.

This verifies release/config rollback and secret filtering; it does not prove
cluster rollout, network connectivity or flock concurrency.
"""
import base64
import http.server
import json
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import threading

SCRIPT = Path(__file__).resolve().parents[2] / 'deploy/scripts/deploy-k8s-service.sh'
SHA = 'a' * 40
REPOSITORY = 'ghcr.io/levanminh04/flash-ticket-platform/payment-service@sha256:'


def fake_kubectl():
    arguments = sys.argv[2:]
    root = Path(os.environ['APP_ROOT'])
    api = root / 'api'
    if arguments[:2] == ['-n', 'flash-ticket']:
        arguments = arguments[2:]
    if (root / 'frontend-only').exists() and any('discovery-server' in arg for arg in arguments):
        sys.exit('Frontend must not query discovery')
    with (root / 'kubectl-calls.jsonl').open('a') as calls:
        calls.write(json.dumps(arguments) + '\n')
    if arguments[:2] == ['get', 'namespace']:
        if '-o' in arguments:
            print(json.dumps({'metadata': {'uid': 'cluster-fixture'}}))
        return
    if arguments[:2] == ['get', 'nodes']:
        print((root / 'nodes.json').read_text() if (root / 'nodes.json').exists() else '{"items": []}')
        return
    if arguments[:3] == ['create', 'secret', 'generic'] and root.name == 'ticket-fixture':
        source = next(a.split('=', 2)[2] for a in arguments if a.startswith('--from-file='))
        print(json.dumps({'apiVersion': 'v1', 'kind': 'Secret',
                          'metadata': {'name': 'ticket-qr-key-ring', 'namespace': 'flash-ticket'},
                          'type': 'Opaque', 'data': {'key-ring.json': base64.b64encode(Path(source).read_bytes()).decode()}}))
    elif arguments[0] == 'create':
        print(Path(arguments[arguments.index('-f') + 1]).read_text())
    elif arguments[:2] in (['delete', 'hpa'], ['delete', 'pdb']):
        kind = 'HorizontalPodAutoscaler' if arguments[1] == 'hpa' else 'PodDisruptionBudget'
        (api / (kind + '.json')).unlink(missing_ok=True)
    elif arguments[:2] in (['get', 'pdb'], ['get', 'hpa']):
        kind = 'PodDisruptionBudget' if arguments[1] == 'pdb' else 'HorizontalPodAutoscaler'
        path = api / (kind + '.json')
        if path.exists():
            print(path.read_text())
            reset = root / 'ticket-hpa-reset-after-read'
            if root.name == 'ticket-fixture' and arguments[1] == 'hpa' and reset.exists():
                reset.unlink()
                document = json.loads(path.read_text())
                document['spec']['maxReplicas'] = 1
                path.write_text(json.dumps(document))
        elif '--ignore-not-found' not in arguments:
            sys.exit('Resource not found')
    elif arguments[:2] == ['apply', 'set-last-applied']:
        resource = json.loads(Path(arguments[-1]).read_text())
        live = json.loads((api / 'Deployment.json').read_text())
        live['metadata'].setdefault('annotations', {})['kubectl.kubernetes.io/last-applied-configuration'] = json.dumps(resource)
        (api / 'Deployment.json').write_text(json.dumps(live))
    elif arguments[0] == 'apply':
        resource = json.loads(Path(arguments[-1]).read_text())
        if resource['kind'] == 'Deployment':
            last_applied = json.dumps(resource)
            deployment_path = api / 'Deployment.json'
            if root.name in ('booking-fixture', 'ticket-fixture', 'payment-ha-fixture') and deployment_path.exists():
                live = json.loads(deployment_path.read_text())
                previous = json.loads(live['metadata']['annotations']['kubectl.kubernetes.io/last-applied-configuration'])
                old_affinity = live['spec']['template']['spec'].get('affinity', {})
                old_applied_affinity = previous['spec']['template']['spec'].get('affinity', {})
                pod = resource['spec']['template']['spec']
                affinity = pod.get('affinity', {})
                # Client-side apply keeps live-only fields that both manifests omit.
                if 'nodeAffinity' in affinity:
                    if affinity['nodeAffinity'] is None:
                        del affinity['nodeAffinity']
                elif 'nodeAffinity' in old_affinity and 'nodeAffinity' not in old_applied_affinity:
                    pod.setdefault('affinity', {})['nodeAffinity'] = old_affinity['nodeAffinity']
                drift = root / {'ticket-fixture': 'keep-ticket-pinning-once',
                                'payment-ha-fixture': 'keep-payment-pinning-once'}.get(root.name, 'keep-booking-pinning-once')
                if drift.exists():
                    drift.unlink()
                    pod.setdefault('affinity', {})['nodeAffinity'] = old_affinity['nodeAffinity']
            desired = root / 'desired'
            if 'replicas' in resource['spec']:
                desired.write_text(str(resource['spec']['replicas']))
            resource['spec']['replicas'] = int(desired.read_text()) if desired.exists() else 1
            resource['metadata'].setdefault('annotations', {})['kubectl.kubernetes.io/last-applied-configuration'] = last_applied
        if (root / 'frontend-only').exists():
            assert resource['kind'] in ('Deployment', 'Service'), 'FE must not apply backend config or Secret'
        if (root.name in ('booking-fixture', 'event-fixture', 'ticket-fixture', 'payment-ha-fixture') and resource['kind'] == 'HorizontalPodAutoscaler'
                and 'minReplicas' in resource.get('spec', {})):
            current_count = int((root / 'desired').read_text())
            desired_count = max(resource['spec']['minReplicas'], min(current_count, resource['spec']['maxReplicas']))
            (root / 'desired').write_text(str(desired_count))
            workload_path = api / 'Deployment.json'
            if workload_path.exists():
                workload = json.loads(workload_path.read_text())
                workload['spec']['replicas'] = desired_count
                workload_path.write_text(json.dumps(workload))
        filename = resource['kind']
        if root.name == 'ticket-fixture' and resource['kind'] == 'Secret':
            filename += '-' + resource['metadata']['name']
        (api / (filename + '.json')).write_text(json.dumps(resource))
    elif arguments[0] == 'rollout':
        if root.name in ('booking-fixture', 'ticket-fixture', 'payment-ha-fixture'):
            live = json.loads((api / 'Deployment.json').read_text())
            affinity = live['spec']['template']['spec'].get('affinity', {})
            if affinity.get('podAntiAffinity') and affinity.get('nodeAffinity'):
                (root / 'rollout-waited-with-pinning').touch()
        drift = root / 'ticket-hpa-drift-after-rollout'
        if root.name == 'ticket-fixture' and drift.exists():
            drift.unlink()
            path = api / 'HorizontalPodAutoscaler.json'
            document = json.loads(path.read_text())
            document['spec']['maxReplicas'] = 2
            path.write_text(json.dumps(document))
            (root / 'ticket-hpa-reset-after-read').touch()
        fail = root / 'fail-once'
        if fail.exists():
            fail.unlink()
            sys.exit(1)
    elif arguments[:2] == ['get', 'deployment']:
        path = api / 'Deployment.json'
        if path.exists():
            live = json.loads(path.read_text())
            if (root / 'desired').exists():
                live['spec']['replicas'] = int((root / 'desired').read_text())
            print(json.dumps(live))
        elif '--ignore-not-found' not in arguments:
            sys.exit('Deployment not found')
    elif arguments[:3] == ['get', 'statefulset', 'discovery-server'] and root.name == 'assistant-fixture':
        print(json.dumps({'spec': {'replicas': 1}}))
    elif arguments[:2] == ['get', 'pods']:
        if not (api / 'Deployment.json').exists():
            print(json.dumps({'items': []}))
            return
        if 'app.kubernetes.io/name=discovery-server,flash-ticket/discovery-generation=peers' in arguments:
            peers = []
            missing = root / 'peer-missing-once'
            if root.name == 'assistant-fixture':
                if missing.exists():
                    missing.unlink()
                else:
                    (root / 'peer-observed').touch()
                    peers = [{'metadata': {'name': 'discovery-server-0'},
                              'status': {'podIP': '127.0.0.1', 'conditions': [{'type': 'Ready', 'status': 'True'}]}}]
            print(json.dumps({'items': peers}))
            return
        deployment = json.loads((api / 'Deployment.json').read_text())
        count = int((root / 'desired').read_text()) if (root / 'desired').exists() else 1
        image = deployment['spec']['template']['spec']['containers'][0]['image']
        print(json.dumps({'items': [{
            'metadata': {'uid': 'fixture-pod' if i == 0 else f'fixture-pod-{i+1}'},
            'spec': {'nodeName': 'fixture-node-0' if (root / 'same-node').exists() else f'fixture-node-{i}',
                     'containers': [{'image': image, 'ports': deployment['spec']['template']['spec']['containers'][0].get('ports', [{'containerPort': 8083}])}]},
            'status': {'podIP': f'10.42.0.{9+i}', 'containerStatuses': [{'ready': True, 'restartCount': 0}]}
        } for i in range(count)]}))
    elif arguments[:2] == ['get', 'service']:
        print(json.dumps({'spec': {'clusterIP': '127.0.0.1', 'ports': [{'port': int((root / 'port').read_text())}]}}))
    else:
        sys.exit('Unexpected kubectl call')


class Registry(http.server.BaseHTTPRequestHandler):
    def do_GET(self):
        root = self.server.fixture_root
        self.server.registry_requests += 1
        count = int((root / 'desired').read_text()) if (root / 'desired').exists() else 1
        missing = root / 'registry-missing-once'
        if missing.exists():
            missing.unlink()
            count = 1
        service, port = {'assistant-fixture': ('assistant-service', 8089),
                         'booking-fixture': ('booking-service', 8082),
                         'event-fixture': ('event-service', 8086),
                         'ticket-fixture': ('ticket-service', 8084)}.get(root.name, ('payment-service', 8083))
        service = getattr(self.server, 'fixture_service', service)
        assert self.path == '/eureka/apps/' + service.upper()
        body = json.dumps({'application': {'instance': [{
            'instanceId': service + ':' + ('fixture-pod' if i == 0 else f'fixture-pod-{i+1}'), 'ipAddr': f'10.42.0.{9+i}',
            'port': {'$': port}, 'status': 'UP'
        } for i in range(count)]}}).encode()
        self.send_response(200)
        self.end_headers()
        self.wfile.write(body)

    def log_message(self, *args):
        pass


def install_activation_fixture(root, state):
    """Produce admission evidence through the real activation controller, not a parallel schema."""
    import runpy
    from unittest import mock
    fixtures = runpy.run_path(str(SCRIPT.parents[2] / '.github/scripts/test-secondary-workloads-activation.py'))
    case = fixtures['ActivationTests']()
    case.setUp()
    try:
        fixture = fixtures['ClusterFixture'](case, epoch=json.loads((state / 'datastore-epoch.json').read_text()))
        old_umask = os.umask(0o077)
        try:
            with mock.patch.object(case.module['time'], 'sleep', return_value=None):
                fixture.actor.apply()
        finally:
            os.umask(old_umask)
        shutil.copytree(fixture.root / 'operations', root / 'operations')
        (root / 'nodes.json').write_text(json.dumps({'items': list(fixture.nodes.values())}))
    finally:
        case.doCleanups()


def secondary_missing_activation_fixtures(parent, bash, inherited_env, scripts, deployment, config):
    for service in ('user-service', 'assistant-service'):
        root = parent / service
        for relative in ('api', 'env', 'state/k8s'):
            (root / relative).mkdir(parents=True)
        state = root / 'state/k8s'
        (state / 'enabled').touch()
        (state / 'capacity-profile.env').write_text('K8S_CAPACITY_PROFILE=k6-full-flow\n')
        (state / 'datastore-epoch.json').write_text(json.dumps({'epoch': 'fixture-epoch', 'endpoints': {}}))
        release = root / 'releases' / SHA / 'deploy'
        app = release / 'k8s' / service
        app.mkdir(parents=True)
        shutil.copytree(scripts, release / 'scripts')
        shutil.copytree(SCRIPT.parents[1] / 'k8s/profiles', release / 'k8s/profiles')
        examples = release / 'k8s/examples'
        examples.mkdir()
        example = SCRIPT.parents[1] / 'k8s/examples' / (service + '.secret.env.example')
        shutil.copyfile(example, examples / example.name)
        keys = [line[:-1] for line in example.read_text(encoding='utf-8').splitlines()
                if line and not line.startswith('#') and line.endswith('=')]
        (root / 'env' / (service + '.env')).write_text(''.join(key + '=' + (
            'mongodb://mongo.fixture/test' if key in ('USER_MONGO_URI', 'MONGO_URI') else 'fixture-only') + '\n' for key in keys))
        manifest = json.loads(json.dumps(deployment).replace('payment-service', service))
        settings = json.loads(json.dumps(config).replace('payment-service', service))
        for name, document in (('deployment', manifest), ('configmap', settings)):
            (app / (name + '.yaml')).write_text(json.dumps(document))
            (root / 'api' / (document['kind'] + '.json')).write_text(json.dumps(document))
        revisions = state / service
        previous = revisions / '1790000000-aaaaaaaaaaaa-1'
        previous.mkdir(parents=True)
        image = REPOSITORY.replace('payment-service', service) + 'a' * 64
        (previous / 'image').write_text(image + '\n')
        (revisions / 'current').write_text(previous.name + '\n')
        (revisions / 'previous').write_text(previous.name + '\n')
        env = {**inherited_env, 'APP_ROOT': root.as_posix()}
        before_api = {p.name: p.read_bytes() for p in (root / 'api').iterdir()}
        before_pointers = {p.name: p.read_bytes() for p in revisions.iterdir() if p.is_file()}
        for mode in ('deploy', 'recreate'):
            (root / 'kubectl-calls.jsonl').write_text('')
            result = subprocess.run([bash, SCRIPT.as_posix(), service, image, SHA, mode],
                env=env, capture_output=True, text=True, timeout=30)
            assert result.returncode and 'SECONDARY_ACTIVATION_REQUIRED' in result.stderr, result.stdout + result.stderr
            assert 'DEPLOY_FAILED' not in result.stderr and 'RESTORED_PREVIOUS' not in result.stderr
            assert 'fixture-only' not in result.stdout + result.stderr
            assert before_api == {p.name: p.read_bytes() for p in (root / 'api').iterdir()}
            assert before_pointers == {p.name: p.read_bytes() for p in revisions.iterdir() if p.is_file()}
            calls = [json.loads(line) for line in (root / 'kubectl-calls.jsonl').read_text().splitlines()]
            assert not any(call[0] in ('apply', 'delete', 'patch', 'rollout', 'exec') for call in calls), calls
    print('Secondary admission fixtures passed: User/Assistant deploy/recreate reject without API mutation or restore.')


def run_fixtures():
    bash = 'C:/Program Files/Git/bin/bash.exe' if os.name == 'nt' else shutil.which('bash')
    assert bash, 'bash required'
    with tempfile.TemporaryDirectory(prefix='ft-k8s-fixture-') as directory:
        root = Path(directory)
        binary = root / 'bin'
        binary.mkdir()
        # Shims allow the same fixture on Windows Git Bash and Linux CI.
        for name, command in {
            'python3': f'exec "{Path(sys.executable).as_posix()}" "$@"',
            'kubectl': f'exec "{Path(sys.executable).as_posix()}" "{Path(__file__).resolve().as_posix()}" --kubectl "$@"',
            'flock': 'exit 0',
        }.items():
            path = binary / name
            path.write_text('#!/usr/bin/env bash\n' + command + '\n')
            path.chmod(0o755)
        env = os.environ.copy()
        env['APP_ROOT'] = root.as_posix()
        env['PATH'] = str(binary) + os.pathsep + env['PATH']
        env.pop('K8S_BOOTSTRAP_SHA', None)
        for path in ('state/k8s', 'api', 'env'):
            (root / path).mkdir(parents=True)
        source = root / 'releases' / SHA / 'deploy/k8s'
        scripts = source.parent / 'scripts'
        scripts.mkdir(parents=True)
        shutil.copyfile(SCRIPT.parent / 'migrate-k8s-discovery.py', scripts / 'migrate-k8s-discovery.py')
        shutil.copyfile(SCRIPT.parent / 'k6-capacity-profile.py', scripts / 'k6-capacity-profile.py')
        if os.name == 'nt':
            # Generic fixture cũng cần nguồn memory giả như Booking/Event trên Windows.
            memory = root / 'meminfo'
            memory.write_text('MemAvailable: 4096000 kB\n')
            migration = scripts / 'migrate-k8s-discovery.py'
            migration.write_text(migration.read_text(encoding='utf-8').replace(
                "Path('/proc/meminfo')", f'Path({memory.as_posix()!r})').replace(
                "['kubectl', '-n', NAMESPACE, *args]",
                f"[{sys.executable!r}, {Path(__file__).resolve().as_posix()!r}, '--kubectl', '-n', NAMESPACE, *args]"), encoding='utf-8')
        if '--ticket-only' in sys.argv:
            ticket_fixture(root / 'ticket-fixture', bash, env, scripts)
            return
        app = source / 'api-gateway'
        app.mkdir(parents=True)
        examples = source / 'examples'
        examples.mkdir()
        (examples / 'api-gateway.secret.env.example').write_text('PG_RW_HOST=\nPG_RO_HOST=\nPG_DB=\nPG_USER=\nPG_PASSWORD=\nRABBITMQ_PASSWORD=\nPAYMENT_SERVICE_CLIENT_SECRET=\n# Optional\n')
        (root / 'env/api-gateway.env').write_text('PG_RW_HOST=writer.fixture\nPG_RO_HOST=reader.fixture\nPG_DB=payment_db\nPG_USER=fixture\nPG_PASSWORD=fixture-db\nRABBITMQ_PASSWORD=fixture-broker\nPAYMENT_SERVICE_CLIENT_SECRET=fixture-client\nRABBITMQ_HOST=localhost\nUNRELATED_SECRET=must-not-import\n')
        deployment = {'apiVersion': 'apps/v1', 'kind': 'Deployment', 'metadata': {'name': 'payment-service'},
                      'spec': {'replicas': 1, 'template': {'metadata': {}, 'spec': {'containers': [{'image': 'render-required'}]}}}}
        deployment['spec']['strategy'] = {'type': 'RollingUpdate', 'rollingUpdate': {'maxUnavailable': 0, 'maxSurge': '100%'}}
        deployment['spec']['template']['spec']['containers'][0]['envFrom'] = [
            {'configMapRef': {'name': 'payment-service-config'}}, {'secretRef': {'name': 'payment-service-secret'}}]
        (app / 'deployment.yaml').write_text(json.dumps(deployment).replace('payment-service', 'api-gateway'))
        config = {'apiVersion': 'v1', 'kind': 'ConfigMap', 'metadata': {'name': 'payment-service-config'}, 'data': {'revision': 'first'}}
        (app / 'configmap.yaml').write_text(json.dumps(config).replace('payment-service', 'api-gateway'))
        secondary_missing_activation_fixtures(root / 'secondary-admission', bash, env, scripts, deployment, config)
        if '--secondary-only' in sys.argv:
            return
        if '--event-only' in sys.argv:
            event_fixture(root / 'event-fixture', bash, env, scripts, deployment, config)
            return
        if '--one-pod-only' in sys.argv:
            payment_ha_fixture(root / 'payment-ha-fixture', bash, env, scripts, deployment, config)
            booking_fixture(root / 'booking-fixture', bash, env, scripts, deployment, config)
            return
        if '--payment-only' in sys.argv:
            payment_ha_fixture(root / 'payment-ha-fixture', bash, env, scripts, deployment, config)
            return
        if '--booking-only' in sys.argv:
            booking_fixture(root / 'booking-fixture', bash, env, scripts, deployment, config)
            return
        server = http.server.ThreadingHTTPServer(('127.0.0.1', 0), Registry)
        server.fixture_root = root
        server.fixture_service = 'api-gateway'
        server.registry_requests = 0
        (root / 'port').write_text(str(server.server_port))
        thread = threading.Thread(target=server.serve_forever, daemon=True)
        thread.start()
        try:
            def deploy(digest, mode='deploy', success=True):
                result = subprocess.run([bash, SCRIPT.as_posix(), 'api-gateway', REPOSITORY.replace('payment-service', 'api-gateway') + digest * 64, SHA, mode],
                                        env=env, text=True, capture_output=True)
                assert (result.returncode == 0) == success, result.stdout + result.stderr
                assert 'fixture-db' not in result.stdout + result.stderr
                return result

            deploy('a', success=False)  # bootstrap must be explicit
            (root / 'state/k8s/enabled').touch()
            (root / 'state/maintenance').touch()
            deploy('a', success=False)
            (root / 'state/maintenance').unlink()
            (app / 'configmap.yaml').rename(app / 'configmap.saved')
            result = deploy('a', success=False)
            assert 'MISSING_MANIFEST' in result.stderr, result.stdout + result.stderr
            (app / 'configmap.saved').rename(app / 'configmap.yaml')
            deploy('a')
            state = root / 'state/k8s/api-gateway'
            first = (state / 'current').read_text()
            secret = json.loads((root / 'api/Secret.json').read_text())['data']
            assert set(secret) == {'PG_RW_HOST', 'PG_RO_HOST', 'PG_DB', 'PG_USER', 'PG_PASSWORD', 'RABBITMQ_PASSWORD', 'PAYMENT_SERVICE_CLIENT_SECRET'}
            assert json.loads((root / 'api/Deployment.json').read_text())['spec']['template']['spec']['containers'][0]['image'] == REPOSITORY.replace('payment-service', 'api-gateway') + 'a' * 64
            config['data']['revision'] = 'second'
            (app / 'configmap.yaml').write_text(json.dumps(config).replace('payment-service', 'api-gateway'))
            (root / 'fail-once').touch()
            result = deploy('b', success=False)
            assert 'RESTORED_PREVIOUS' in result.stderr
            assert json.loads((root / 'api/ConfigMap.json').read_text())['data']['revision'] == 'first'
            assert (state / 'current').read_text() == first
            deploy('b')
            assert (state / 'previous').read_text() == first
            deploy('a', 'rollback')
            assert json.loads((root / 'api/ConfigMap.json').read_text())['data']['revision'] == 'first'
            deploy('c', 'rollback', success=False)  # no matching config snapshot
            # The dry-run/defaulted Deployment still has replicas=1. HPA owns the live 2.
            hpa = {'apiVersion': 'autoscaling/v2', 'kind': 'HorizontalPodAutoscaler',
                   'metadata': {'name': 'api-gateway', 'namespace': 'flash-ticket'},
                   'spec': {'minReplicas': 1, 'maxReplicas': 2}}
            (app / 'hpa.yaml').write_text(json.dumps(hpa))
            (root / 'desired').write_text('2')
            (root / 'registry-missing-once').touch()
            before_registry = server.registry_requests
            placement = {'nodeAffinity': {'requiredDuringSchedulingIgnoredDuringExecution': {
                'nodeSelectorTerms': [{'matchExpressions': [
                    {'key': 'kubernetes.io/hostname', 'operator': 'In', 'values': ['ft84', 'server-2']},
                ]}],
            }}}
            pod_spec = deployment['spec']['template']['spec']
            pod_spec['affinity'] = placement
            (app / 'deployment.yaml').write_text(json.dumps(deployment).replace('payment-service', 'api-gateway'))
            deploy('c')
            restricted = (state / 'current').read_text().strip()
            snapshot = json.loads((state / restricted / 'deployment.json').read_text())
            assert snapshot['spec']['template']['spec']['affinity'] == placement
            live = json.loads((root / 'api/Deployment.json').read_text())
            assert live['spec']['replicas'] == 2
            assert live['spec']['template']['spec']['affinity'] == placement
            assert 'replicas' not in json.loads(live['metadata']['annotations']['kubectl.kubernetes.io/last-applied-configuration'])['spec']
            assert server.registry_requests - before_registry >= 2, 'Must wait for BOTH Eureka instances'
            assert json.loads((root / 'api/HorizontalPodAutoscaler.json').read_text())['spec']['maxReplicas'] == 2
            del pod_spec['affinity']
            (app / 'deployment.yaml').write_text(json.dumps(deployment).replace('payment-service', 'api-gateway'))
            hpa['spec']['maxReplicas'] = 3
            (app / 'hpa.yaml').write_text(json.dumps(hpa))
            (root / 'fail-once').touch()
            result = deploy('d', success=False)
            assert 'RESTORED_PREVIOUS' in result.stderr
            restored = json.loads((root / 'api/Deployment.json').read_text())
            assert restored['spec']['template']['spec']['affinity'] == placement
            assert (state / 'current').read_text().strip() == restricted
            assert json.loads((root / 'api/HorizontalPodAutoscaler.json').read_text())['spec']['maxReplicas'] == 2
            assert int((root / 'desired').read_text()) == 2
            # Trở về snapshot trước HPA chưa có ràng buộc lịch.
            deploy('a', 'rollback')
            assert not (root / 'api/HorizontalPodAutoscaler.json').exists()
            restored = json.loads((root / 'api/Deployment.json').read_text())
            assert restored['spec']['replicas'] == 1
            assert 'affinity' not in restored['spec']['template']['spec']
            print('K8s deploy fixtures passed: gates, secrets, image/config rollback, multi-Pod/Eureka, HPA ownership and placement rollback.')
        finally:
            server.shutdown()
            server.server_close()

        # FE độc lập: không env/config/Secret, không server Eureka hoặc migration helper.
        frontend_root = root / 'frontend-fixture'
        for path in ('state/k8s', 'api'):
            (frontend_root / path).mkdir(parents=True)
        env['APP_ROOT'] = frontend_root.as_posix()
        (frontend_root / 'frontend-only').touch()
        (frontend_root / 'state/k8s/enabled').touch()
        frontend_source = frontend_root / 'releases' / SHA / 'deploy'
        frontend_app = frontend_source / 'k8s/frontend'
        frontend_app.mkdir(parents=True)
        (frontend_source / 'scripts').mkdir()
        (frontend_source / 'scripts/migrate-k8s-discovery.py').write_text('raise AssertionError("FE called discovery migration")\n')
        frontend_deployment = json.loads(json.dumps(deployment))
        frontend_deployment['metadata']['name'] = 'frontend'
        frontend_deployment['spec']['template']['spec']['containers'][0]['ports'] = [{'containerPort': 5173}]
        (frontend_app / 'deployment.yaml').write_text(json.dumps(frontend_deployment))
        (frontend_app / 'service.yaml').write_text(json.dumps({
            'apiVersion': 'v1', 'kind': 'Service', 'metadata': {'name': 'frontend'},
            'spec': {'selector': {'app.kubernetes.io/name': 'frontend'}, 'ports': [{'port': 5173, 'targetPort': 5173}]}}))
        frontend_repository = REPOSITORY.replace('payment-service', 'frontend')
        frontend_state = frontend_root / 'state/k8s/frontend'
        current_image = frontend_root / 'state/k8s/frontend.current'
        (frontend_root / 'fail-once').touch()
        result = subprocess.run([bash, SCRIPT.as_posix(), 'frontend', frontend_repository + 'a' * 64, SHA, 'deploy'],
                                env=env, text=True, capture_output=True)
        assert result.returncode != 0 and 'NO_PREVIOUS_K8S_REVISION' in result.stderr, result.stdout + result.stderr
        assert not current_image.exists() and not (frontend_state / 'current').exists()
        for digest, mode in [('a', 'deploy'), ('a', 'recreate'), ('b', 'deploy')]:
            before = (frontend_state / 'current').read_text() if (frontend_state / 'current').exists() else None
            result = subprocess.run([bash, SCRIPT.as_posix(), 'frontend', frontend_repository + digest * 64, SHA, mode],
                                    env=env, text=True, capture_output=True)
            assert result.returncode == 0, result.stdout + result.stderr
            assert current_image.read_text().strip() == frontend_repository + digest * 64
            assert (frontend_state / 'current').read_text() != before
        before = (frontend_state / 'current').read_text()
        (frontend_root / 'fail-once').touch()
        result = subprocess.run([bash, SCRIPT.as_posix(), 'frontend', frontend_repository + 'c' * 64, SHA, 'deploy'],
                                env=env, text=True, capture_output=True)
        assert result.returncode != 0 and 'RESTORED_PREVIOUS' in result.stderr, result.stdout + result.stderr
        assert (frontend_state / 'current').read_text() == before
        assert current_image.read_text().strip() == frontend_repository + 'b' * 64
        assert json.loads((frontend_root / 'api/Deployment.json').read_text())['spec']['template']['spec']['containers'][0]['image'] == frontend_repository + 'b' * 64
        result = subprocess.run([bash, SCRIPT.as_posix(), 'frontend', frontend_repository + 'a' * 64, SHA, 'rollback'],
                                env=env, text=True, capture_output=True)
        assert result.returncode == 0, result.stdout + result.stderr
        assert current_image.read_text().strip() == frontend_repository + 'a' * 64
        before = (frontend_state / 'current').read_text()
        for service, image, commit, mode, reason in [
            ('frontend', REPOSITORY + 'a' * 64, SHA, 'deploy', 'INVALID_IMAGE'),
            ('frontend', frontend_repository + 'a' * 63, SHA, 'deploy', 'INVALID_IMAGE'),
            ('frontend', frontend_repository + 'a' * 64, 'bad', 'deploy', 'INVALID_SHA'),
            ('frontend', frontend_repository + 'a' * 64, SHA, 'bad', 'INVALID_MODE'),
            ('unknown', frontend_repository + 'a' * 64, SHA, 'deploy', 'UNKNOWN_SERVICE'),
            ('frontend', frontend_repository + 'c' * 64, SHA, 'rollback', 'ROLLBACK_CONFIG_NOT_FOUND'),
        ]:
            result = subprocess.run([bash, SCRIPT.as_posix(), service, image, commit, mode], env=env, text=True, capture_output=True)
            assert result.returncode != 0 and reason in result.stderr, result.stdout + result.stderr
            assert (frontend_state / 'current').read_text() == before
        assert not list(frontend_state.rglob('secret*.json'))
        assert not list(frontend_state.rglob('discovery*.json'))
        assert not (frontend_root / 'api/ConfigMap.json').exists()
        assert not (frontend_root / 'api/Secret.json').exists()

        # Guard chạy trước docker login; marker enabled chung vẫn cho phép Compose trước bootstrap FE.
        docker = binary / 'docker'
        docker.write_text('#!/usr/bin/env bash\nprintf called > "$APP_ROOT/docker-called"\nexit 79\n')
        docker.chmod(0o755)
        env['REGISTRY_USER'] = 'fixture'
        compose = SCRIPT.parent / 'deploy-service.sh'
        for migrated in (True, False):
            if not migrated:
                current_image.unlink()
            result = subprocess.run([bash, compose.as_posix(), 'frontend', frontend_repository + 'a' * 64, SHA],
                                    input='fixture-token\n', env=env, text=True, capture_output=True)
            assert result.returncode == (64 if migrated else 79), result.stdout + result.stderr
            assert (frontend_root / 'docker-called').exists() == (not migrated)
            if migrated:
                assert 'has migrated to K8s' in result.stdout
        print('Frontend fixtures passed: no backend dependencies, deploy/recreate/rollback, failure state, validation and Compose migration guard.')

        # Synthetic Assistant manifests exercise bootstrap and a single Ready Eureka peer.
        assistant_root = root / 'assistant-fixture'
        for path in ('state/k8s', 'api', 'env'):
            (assistant_root / path).mkdir(parents=True)
        env['APP_ROOT'] = assistant_root.as_posix()
        (assistant_root / 'state/k8s/enabled').touch()
        assistant_source = assistant_root / 'releases' / SHA / 'deploy'
        assistant_app = assistant_source / 'k8s/assistant-service'
        assistant_app.mkdir(parents=True)
        shutil.copytree(scripts, assistant_source / 'scripts')
        assistant_examples = assistant_source / 'k8s/examples'
        assistant_examples.mkdir()
        template = 'assistant-service.secret.env.example'
        shutil.copyfile(SCRIPT.parents[1] / 'k8s/examples' / template, assistant_examples / template)
        for name, document in [('deployment', deployment), ('configmap', config)]:
            fixture = json.loads(json.dumps(document).replace('payment-service', 'assistant-service'))
            if name == 'deployment':
                fixture['spec']['template']['spec']['containers'][0]['ports'] = [{'containerPort': 8089}]
            else:
                fixture['data'].update(REDIS_HOST='redis-standalone', REDIS_PORT='6379')
            (assistant_app / (name + '.yaml')).write_text(json.dumps(fixture))
        assistant_env = assistant_root / 'env/assistant-service.env'
        assistant_env.write_text('REDIS_PASSWORD=fixture-redis\nUNRELATED_SECRET=fixture-ignored\n')
        assistant_repository = REPOSITORY.replace('payment-service', 'assistant-service')
        command = [bash, SCRIPT.as_posix(), 'assistant-service', assistant_repository + 'a' * 64, SHA, 'deploy']
        result = subprocess.run(command, env=env, text=True, capture_output=True)
        assert result.returncode != 0 and 'MISSING_SECRET_KEYS ASSISTANT_MODEL_API_KEY' in result.stderr
        assert not (assistant_root / 'api/Secret.json').exists()
        with assistant_env.open('a') as stream:
            stream.write('ASSISTANT_MODEL_API_KEY=fixture-model\n')
        (assistant_root / 'fail-once').touch()
        result = subprocess.run(command, env=env, text=True, capture_output=True)
        assert result.returncode != 0 and 'NO_PREVIOUS_K8S_REVISION' in result.stderr
        assert 'no Compose fallback' in result.stderr and 'RESTORED_PREVIOUS' not in result.stderr
        assert not (assistant_root / 'state/k8s/assistant-service/current').exists()
        assert not (assistant_root / 'state/k8s/assistant-service.current').exists()
        assert not any(value in result.stdout + result.stderr for value in ('fixture-redis', 'fixture-ignored', 'fixture-model'))
        secret = json.loads((assistant_root / 'api/Secret.json').read_text())['data']
        assert set(secret) == {'REDIS_PASSWORD', 'ASSISTANT_MODEL_API_KEY'}
        # Initially no peer pod. The Service still responds, but must not be used as a fallback.
        (assistant_root / 'peer-missing-once').touch()
        with http.server.ThreadingHTTPServer(('127.0.0.1', 8761), Registry) as server:
            server.fixture_root = assistant_root
            server.registry_requests = 0
            (assistant_root / 'port').write_text(str(server.server_port))
            threading.Thread(target=server.serve_forever, daemon=True).start()
            try:
                result = subprocess.run(command, env=env, text=True, capture_output=True, timeout=90)
                assert result.returncode == 0, result.stdout + result.stderr
                assert (assistant_root / 'peer-observed').exists(), 'Must wait for the required Ready peer'
                assert server.registry_requests == 1, 'Must not query the Service when the required peer is missing'
                assert (assistant_root / 'state/k8s/assistant-service.current').read_text().strip() == assistant_repository + 'a' * 64
                live = json.loads((assistant_root / 'api/Deployment.json').read_text())
                assert live['spec']['replicas'] == 1
                assert live['spec']['template']['spec']['containers'][0]['image'] == assistant_repository + 'a' * 64

                manifest = assistant_app / 'configmap.yaml'
                state = assistant_root / 'state/k8s/assistant-service'
                baseline = (state / 'current').read_text()
                standalone_config = json.loads(manifest.read_text())
                assert standalone_config['data']['REDIS_HOST'] == 'redis-standalone'
                assert standalone_config['data']['REDIS_PORT'] == '6379'
                fixture_env = assistant_env.read_text()
                assert fixture_env.count('REDIS_PASSWORD=fixture-redis\n') == 1
                revisions = []
                for revision in ('first', 'second'):
                    standalone_config['data']['ASSISTANT_REDIS_KEY_PREFIX'] = f'fixture-{revision}'
                    manifest.write_text(json.dumps(standalone_config))
                    assistant_env.write_text(fixture_env.replace(
                        'REDIS_PASSWORD=fixture-redis\n', f'REDIS_PASSWORD=fixture-redis-{revision}\n'))
                    result = subprocess.run(command, env=env, text=True, capture_output=True, timeout=90)
                    assert result.returncode == 0, result.stdout + result.stderr
                    assert f'fixture-redis-{revision}' not in result.stdout + result.stderr
                    assert json.loads((assistant_root / 'api/ConfigMap.json').read_text()) == standalone_config
                    deployed = json.loads((assistant_root / 'api/Secret.json').read_text())['data']
                    assert set(deployed) == set(secret)
                    assert base64.b64decode(deployed['REDIS_PASSWORD']).decode() == f'fixture-redis-{revision}'
                    assert {key: deployed[key] for key in secret if key != 'REDIS_PASSWORD'} == {
                        key: value for key, value in secret.items() if key != 'REDIS_PASSWORD'}
                    live = json.loads((assistant_root / 'api/Deployment.json').read_text())
                    assert live['spec']['template']['spec']['containers'][0]['image'] == assistant_repository + 'a' * 64
                    revisions.append(((state / 'current').read_text(), deployed,
                                      json.loads(manifest.read_text())))
                first, second = revisions
                assert first[0] != baseline and second[0] != first[0]
                assert second[1]['REDIS_PASSWORD'] != first[1]['REDIS_PASSWORD']
                assert second[2] != first[2]
                assert (state / 'previous').read_text() == first[0]
                # Rollout lỗi phải phục hồi revision hiện tại, không lấy cấu hình bootstrap cũ.
                standalone_config['data']['ASSISTANT_REDIS_KEY_PREFIX'] = 'fixture-failed'
                manifest.write_text(json.dumps(standalone_config))
                assistant_env.write_text(fixture_env.replace(
                    'REDIS_PASSWORD=fixture-redis\n', 'REDIS_PASSWORD=fixture-redis-failed\n'))
                (assistant_root / 'fail-once').touch()
                result = subprocess.run(command, env=env, text=True, capture_output=True, timeout=90)
                assert result.returncode != 0 and 'RESTORED_PREVIOUS' in result.stderr
                assert 'fixture-redis-failed' not in result.stdout + result.stderr
                assert (state / 'current').read_text() == second[0]
                assert json.loads((assistant_root / 'api/ConfigMap.json').read_text()) == second[2]
                assert json.loads((assistant_root / 'api/Secret.json').read_text())['data'] == second[1]
                result = subprocess.run([*command[:-1], 'rollback'], env=env, text=True, capture_output=True, timeout=90)
                assert result.returncode == 0, result.stdout + result.stderr
                assert (state / 'current').read_text() == first[0]
                assert json.loads((assistant_root / 'api/ConfigMap.json').read_text()) == first[2]
                assert json.loads((assistant_root / 'api/Secret.json').read_text())['data'] == first[1]
            finally:
                server.shutdown()
        print('Assistant fixtures passed: bootstrap, allowlist, Eureka and same-image standalone revision rollback.')
        booking_fixture(root / 'booking-fixture', bash, env, scripts, deployment, config)
        event_fixture(root / 'event-fixture', bash, env, scripts, deployment, config)
        ticket_fixture(root / 'ticket-fixture', bash, env, scripts)
        payment_ha_fixture(root / 'payment-ha-fixture', bash, env, scripts, deployment, config)


def payment_ha_fixture(root, bash, env, scripts, deployment, config):
    env = dict(env, APP_ROOT=root.as_posix())
    for name in ('state/k8s', 'api', 'env'):
        (root / name).mkdir(parents=True)
    (root / 'state/k8s/enabled').touch()
    deploy = root / 'releases' / SHA / 'deploy'
    app = deploy / 'k8s/payment-service'
    app.mkdir(parents=True)
    shutil.copytree(scripts, deploy / 'scripts')
    memory = root / 'meminfo'
    memory.write_text('MemAvailable: 4194304 kB\n')
    migration = deploy / 'scripts/migrate-k8s-discovery.py'
    migration.write_text(migration.read_text(encoding='utf-8')
                         .replace("Path('/proc/meminfo')", f'Path({memory.as_posix()!r})')
                         .replace("['kubectl', '-n', NAMESPACE, *args]", f"[{sys.executable!r}, {Path(__file__).resolve().as_posix()!r}, '--kubectl', '-n', NAMESPACE, *args]"), encoding='utf-8')
    examples = deploy / 'k8s/examples'
    examples.mkdir()
    template = 'payment-service.secret.env.example'
    shutil.copyfile(SCRIPT.parents[1] / 'k8s/examples' / template, examples / template)
    manifest = json.loads(json.dumps(deployment))
    manifest['metadata'].update(name='payment-service', namespace='flash-ticket')
    manifest['spec'].pop('replicas', None)
    selector = {'matchLabels': {'app.kubernetes.io/name': 'payment-service'}}
    manifest['spec'].update(selector=selector, minReadySeconds=75,
                            strategy={'type': 'RollingUpdate', 'rollingUpdate': {'maxUnavailable': 0, 'maxSurge': 1}})
    manifest['spec']['template']['metadata'] = {'labels': selector['matchLabels']}
    pod = manifest['spec']['template']['spec']
    pod['terminationGracePeriodSeconds'] = 180
    pod['containers'][0].update(name='payment-service', ports=[{'containerPort': 8083}], envFrom=[
        {'configMapRef': {'name': 'payment-service-config'}}, {'secretRef': {'name': 'payment-service-secret'}},
    ])
    pod['affinity'] = {'podAntiAffinity': {'requiredDuringSchedulingIgnoredDuringExecution': [{
        'labelSelector': selector, 'namespaces': ['flash-ticket'], 'topologyKey': 'kubernetes.io/hostname',
    }]}}
    hpa = {'apiVersion': 'autoscaling/v2', 'kind': 'HorizontalPodAutoscaler',
           'metadata': {'name': 'payment-service', 'namespace': 'flash-ticket'},
           'spec': {'scaleTargetRef': {'apiVersion': 'apps/v1', 'kind': 'Deployment', 'name': 'payment-service'},
                    'minReplicas': 1, 'maxReplicas': 1}}
    pdb = {'apiVersion': 'policy/v1', 'kind': 'PodDisruptionBudget',
           'metadata': {'name': 'payment-service', 'namespace': 'flash-ticket'},
           'spec': {'minAvailable': 1, 'selector': selector}}
    config = json.loads(json.dumps(config))
    config['metadata'].update(name='payment-service-config', namespace='flash-ticket')
    config['data'].pop('PAYMENT_DB_URL', None)
    config['data'].pop('PAYMENT_DB_USERNAME', None)
    service = {'apiVersion': 'v1', 'kind': 'Service', 'metadata': {'name': 'payment-service', 'namespace': 'flash-ticket'}}
    for name, document in [('deployment', manifest), ('configmap', config), ('service', service), ('hpa', hpa), ('pdb', pdb)]:
        (app / (name + '.yaml')).write_text(json.dumps(document))
    (root / 'desired').write_text('1')
    env_file = root / 'env/payment-service.env'
    state = root / 'state/k8s/payment-service'
    business = {'RABBITMQ_PASSWORD': 'fixture-payment-broker', 'PAYMENT_SERVICE_CLIENT_SECRET': 'fixture-payment-client',
                'VNPAY_HASH_SECRET': 'fixture-payment-hash', 'VNPAY_TMN_CODE': 'fixture-payment-merchant',
                'REDIS_PASSWORD': 'fixture-payment-redis'}
    database = {'PG_RW_HOST': 'writer.fixture', 'PG_RO_HOST': 'reader.fixture', 'PG_DB': 'payment_db',
                'PG_USER': 'fixture_payment', 'PG_PASSWORD': 'fixture-db-value',
                'PG_WRITE_POOL_SIZE': '5', 'PG_READ_POOL_SIZE': '2'}
    command = [bash, SCRIPT.as_posix(), 'payment-service', REPOSITORY + 'd' * 64, SHA]

    def run(values, mode='deploy'):
        env_file.write_text(''.join(f'{k}={v}\n' for k, v in {**business, **database, **values}.items()), encoding='utf-8')
        result = subprocess.run([*command, mode], env=env, capture_output=True, text=True, timeout=90)
        assert not any(v in result.stdout + result.stderr for v in ('fixture-db-value', 'fixture-payment-broker', 'legacy-db-value', 'fixture-payment-redis'))
        return result

    def live(kind):
        return json.loads((root / 'api' / (kind + '.json')).read_text())

    def reject(values, marker):
        before = {p.name: p.read_bytes() for p in (root / 'api').glob('*.json')}
        pointers = {p.name: p.read_bytes() for p in state.glob('*') if p.is_file()}
        result = run(values)
        assert result.returncode and marker in result.stderr, result.stdout + result.stderr
        assert before == {p.name: p.read_bytes() for p in (root / 'api').glob('*.json')}
        assert pointers == {p.name: p.read_bytes() for p in state.glob('*') if p.is_file()}

    with http.server.ThreadingHTTPServer(('127.0.0.1', 0), Registry) as server:
        server.fixture_root = root
        server.registry_requests = 0
        (root / 'port').write_text(str(server.server_port))
        threading.Thread(target=server.serve_forever, daemon=True).start()
        try:
            result = run({})
            assert result.returncode == 0, 'PAYMENT_PG_FORMAT_REJECTED: ' + result.stdout + result.stderr
            first = (state / 'current').read_text().strip()
            secret = {k: base64.b64decode(v).decode() for k, v in live('Secret')['data'].items()}
            assert all(secret.get(k) == v for k, v in database.items()), 'PAYMENT_PG_KEYS_NOT_RENDERED'
            assert secret.get('REDIS_PASSWORD') == business['REDIS_PASSWORD'], 'PAYMENT_REDIS_KEY_NOT_RENDERED'
            reject({'REDIS_PASSWORD': ''}, 'MISSING_SECRET_KEYS REDIS_PASSWORD')
            assert not any(k.startswith('PAYMENT_REPORT_REPLICA_') or k.startswith('PAYMENT_DB_') for k in secret)
            assert live('Deployment')['spec']['replicas'] == 1
            assert live('HorizontalPodAutoscaler')['spec'] == hpa['spec']
            assert live('PodDisruptionBudget')['spec'] == pdb['spec']
            assert not (state / first / 'writer-baseline').exists()
            for key in ('PG_RW_HOST', 'PG_RO_HOST', 'PG_DB', 'PG_USER', 'PG_PASSWORD'):
                reject({key: ''}, 'MISSING_SECRET_KEYS')
            for key in ('PG_WRITE_POOL_SIZE', 'PG_READ_POOL_SIZE'):
                for value in ('0', '-1', 'invalid'):
                    reject({key: value}, 'INVALID_PAYMENT_DB_POOL')
            for values in ({'PG_RO_HOST': 'writer.fixture'}, {'PG_RO_HOST': 'reader.fixture,writer.fixture'},
                           {'PG_RW_HOST': 'jdbc:postgresql://writer.fixture'}, {'PG_DB': 'payment_db?sslmode=disable'}):
                reject(values, 'INVALID_PAYMENT_DB_ENDPOINT')
            for key in ('PAYMENT_REPORT_REPLICA_ENABLED', 'PAYMENT_DB_PASSWORD'):
                reject({key: 'false'}, 'RETIRED_PAYMENT_DB_KEYS')
            for wrong_min, wrong_max in ((1, 2), (0, 0)):
                (app / 'hpa.yaml').write_text(json.dumps(dict(hpa, spec=dict(hpa['spec'], minReplicas=wrong_min, maxReplicas=wrong_max))))
                reject({}, 'INVALID_PAYMENT_POD_HA')
            (app / 'hpa.yaml').write_text(json.dumps(hpa))
            # Format mới không được giả legacy bằng cách xóa đồng thời PDB/anti-affinity.
            stripped = json.loads(json.dumps(manifest))
            stripped['spec']['template']['spec'].pop('affinity')
            (app / 'deployment.yaml').write_text(json.dumps(stripped))
            (app / 'pdb.yaml').unlink()
            try:
                reject({}, 'INVALID_PAYMENT_POD_HA')
            finally:
                (app / 'deployment.yaml').write_text(json.dumps(manifest))
                (app / 'pdb.yaml').write_text(json.dumps(pdb))
            for extra in ({'PG_RO_HOST': 'override.fixture'}, {'SPRING_APPLICATION_JSON': '{"app":{"db":{"read":{"jdbc-url":"override"}}}}'},
                          {'JAVA_TOOL_OPTIONS': '-Dapp.db.read.jdbc-url=override'}, {'SPRING_PROFILES_ACTIVE': 'override'}):
                (app / 'configmap.yaml').write_text(json.dumps(dict(config, data=dict(config['data'], **extra))))
                reject({}, 'INVALID_PAYMENT_DB_SOURCE')
            (app / 'configmap.yaml').write_text(json.dumps(config))
            assert run({}, 'recreate').returncode == 0
            newest = (state / 'current').read_text().strip()
            assert newest != first and (state / 'previous').read_text().strip() == first
            # Dùng snapshot cũ đầy đủ, image khác, không sửa env schema của snapshot khi restore.
            legacy = state / ('1700000000-' + SHA[:12] + '-778')
            shutil.copytree(state / newest, legacy)
            legacy_image = REPOSITORY + 'e' * 64
            (legacy / 'image').write_text(legacy_image + '\n')
            old = json.loads((legacy / 'deployment.json').read_text())
            old['spec']['template']['metadata']['annotations']['flash-ticket/release'] = legacy.name
            old['spec']['template']['spec']['containers'][0]['image'] = legacy_image
            # Snapshot lịch sử giữ surge=1 và hard anti-affinity, không lấy policy mới từ candidate.
            old['spec']['strategy'] = {'type': 'RollingUpdate', 'rollingUpdate': {'maxUnavailable': 0, 'maxSurge': 1}}
            old['spec']['template']['spec']['affinity'] = json.loads(json.dumps(manifest['spec']['template']['spec']['affinity']))
            (legacy / 'deployment.json').write_text(json.dumps(old))
            old_config = json.loads((legacy / 'configmap.json').read_text())
            old_config['data'].update(PAYMENT_DB_URL='jdbc:postgresql://writer.fixture:5432/payment_db', PAYMENT_DB_USERNAME='legacy_payment')
            (legacy / 'configmap.json').write_text(json.dumps(old_config))
            old_secret = dict(business, PAYMENT_DB_PASSWORD='legacy-db-value', PAYMENT_REPORT_REPLICA_ENABLED='false')
            document = json.loads((legacy / 'secret-env.json').read_text())
            document['data'] = {k: base64.b64encode(v.encode()).decode() for k, v in old_secret.items()}
            (legacy / 'secret-env.json').write_text(json.dumps(document))
            old_hpa = dict(hpa, spec=dict(hpa['spec'], minReplicas=2, maxReplicas=2))
            (legacy / 'hpa.json').write_text(json.dumps(old_hpa))
            (state / 'previous').write_text(legacy.name + '\n')
            command[3] = legacy_image
            assert run({}, 'rollback').returncode == 0
            assert (state / 'current').read_text().strip() == legacy.name
            assert live('Secret') == document
            assert live('Deployment')['spec']['template']['spec']['containers'][0]['image'] == legacy_image
            assert live('Deployment')['spec']['replicas'] == 2
            # Giữ characterization placementHA2 độc lập với reader gate đã retired.
            legacy_check = SCRIPT.read_text(encoding='utf-8').split(
                '    if python3 - "$revision" "$service" "$capacity_helper" 2>"$revision/rollout-check.error" <<\'PY\'\n', 1)[1].split('\nPY\n', 1)[0]
            pods_path = legacy / 'live-pods.json'
            original_pods = pods_path.read_bytes()
            for placement_fault in ('same-node', 'missing-node'):
                wrong_pods = json.loads(original_pods)
                for item in wrong_pods['items']:
                    if placement_fault == 'same-node':
                        item['spec']['nodeName'] = 'same-node'
                    else:
                        item['spec'].pop('nodeName', None)
                pods_path.write_text(json.dumps(wrong_pods))
                try:
                    checked = subprocess.run([sys.executable, '-I', '-c', legacy_check, str(legacy), 'payment-service'], capture_output=True, text=True, timeout=15)
                    assert checked.returncode and 'PAYMENT_HA_NODE_PLACEMENT_MISMATCH' in checked.stderr
                finally:
                    pods_path.write_bytes(original_pods)
            # Fail new rollout từ legacy: auto restore old image/config/Secret/HPA/PDB nguyên trạng.
            command[3] = REPOSITORY + 'd' * 64
            (root / 'fail-once').touch()
            result = run({})
            assert result.returncode and 'RESTORED_PREVIOUS' in result.stderr, result.stdout + result.stderr
            assert (state / 'current').read_text().strip() == legacy.name
            assert live('Secret') == document
            assert live('Deployment')['spec']['template']['spec']['containers'][0]['image'] == legacy_image
            assert (root / 'state/k8s/payment-service.current').read_text().strip() == legacy_image
            assert run({}).returncode == 0
            newest = (state / 'current').read_text().strip()
            assert (state / 'previous').read_text().strip() == legacy.name
            assert live('Deployment')['spec']['replicas'] == 1
            # Rollback old -> new dùng đúng snapshot mới, không đọc lại env-file đang có.
            (state / 'previous').write_text(newest + '\n')
            env_file.unlink()
            result = subprocess.run([*command, 'rollback'], env=env, capture_output=True, text=True, timeout=90)
            assert result.returncode == 0, result.stdout + result.stderr
            assert all(k in live('Secret')['data'] for k in database)
            snapshot = state / newest
            check_source = SCRIPT.read_text(encoding='utf-8').split(
                '    if python3 - "$revision" "$service" "$capacity_helper" 2>"$revision/rollout-check.error" <<\'PY\'\n', 1)[1].split('\nPY\n', 1)[0]
            for file, change, marker in [('hpa-live.json', 'hpa', 'PAYMENT_HA_REPLICA_COUNT_MISMATCH'),
                                          ('pdb-live.json', 'pdb', 'PAYMENT_HA_PDB_MISMATCH'),
                                          ('live-deployment.json', 'affinity', 'PAYMENT_HA_AFFINITY_MISMATCH')]:
                path = snapshot / file
                original = path.read_bytes()
                wrong = json.loads(original)
                if change == 'hpa':
                    wrong['spec']['maxReplicas'] = 3
                elif change == 'pdb':
                    wrong['spec']['selector'] = {'matchLabels': {'app.kubernetes.io/name': 'booking-service'}}
                else:
                    wrong['spec']['template']['spec']['affinity'] = {'podAntiAffinity': {'requiredDuringSchedulingIgnoredDuringExecution': []}}
                path.write_text(json.dumps(wrong))
                try:
                    checked = subprocess.run([sys.executable, '-I', '-c', check_source, str(snapshot), 'payment-service', str(SCRIPT.parent / 'k6-capacity-profile.py')], capture_output=True, text=True, timeout=15)
                    assert checked.returncode and marker in checked.stderr, checked.stdout + checked.stderr
                finally:
                    path.write_bytes(original)
            # Legacy absent-PDB giữ pinning/HPA lịch sử và chỉ xóa Payment PDB.
            (legacy / 'pdb.json').unlink()
            pinning = {'nodeAffinity': {'requiredDuringSchedulingIgnoredDuringExecution': {'nodeSelectorTerms': [{'matchExpressions': [
                {'key': 'kubernetes.io/hostname', 'operator': 'In', 'values': ['ft84', 'server-2']},
            ]}]}}}
            old['spec']['template']['spec']['affinity'] = pinning
            (legacy / 'deployment.json').write_text(json.dumps(old))
            old_hpa['spec'].update(minReplicas=1, maxReplicas=2)
            (legacy / 'hpa.json').write_text(json.dumps(old_hpa))
            (state / 'previous').write_text(legacy.name + '\n')
            command[3] = legacy_image
            assert run({}, 'rollback').returncode == 0
            assert not (root / 'api/PodDisruptionBudget.json').exists()
            assert live('Deployment')['spec']['template']['spec']['affinity'] == pinning

            # Capacity path phải qua chính deploy wrapper, không chỉ unit-test renderer.
            shutil.copyfile(SCRIPT.parent / 'k6-capacity-profile.py', deploy / 'scripts/k6-capacity-profile.py')
            shutil.copytree(SCRIPT.parents[1] / 'k8s/profiles/k6-full-flow', deploy / 'k8s/profiles/k6-full-flow')
            global_state = root / 'state/k8s'
            (global_state / 'capacity-profile.env').write_text('K8S_CAPACITY_PROFILE=k6-full-flow\n')
            (global_state / 'datastore-epoch.json').write_text(json.dumps({
                'epoch': 'target-fixture', 'phase': 'destination-started',
                'endpoints': {'PG_RW_HOST': 'writer.fixture', 'PG_RO_HOST': 'reader.fixture'}}))
            unpinned = live('Deployment')
            unpinned['spec']['template']['spec']['affinity'].pop('nodeAffinity', None)
            (root / 'api/Deployment.json').write_text(json.dumps(unpinned))
            command[3] = REPOSITORY + 'd' * 64
            result = run({'PG_WRITE_POOL_SIZE': '8'})
            assert result.returncode == 0, 'K6_PROFILE_FORWARD_FAILED: ' + result.stdout + result.stderr
            k6_current = (state / 'current').read_text()
            assert live('Deployment')['spec']['replicas'] == 3
            assert live('Deployment')['spec']['template']['spec']['nodeSelector'] == {'flash-ticket/role': 'application'}
            assert live('HorizontalPodAutoscaler')['spec']['minReplicas'] == 3
            assert live('ConfigMap')['data']['PAYMENT_OUTBOX_PUBLISH_BATCH_SIZE'] == '100'
            assert json.loads((state / k6_current.strip() / 'capacity-profile.json').read_text())['datastoreEpoch'] == 'target-fixture'
            reject({'PG_WRITE_POOL_SIZE': '9'}, 'CAPACITY_RENDER_REJECTED')
            assert run({'PG_WRITE_POOL_SIZE': '8'}).returncode == 0
            k6_current = (state / 'current').read_text()
            (root / 'state/maintenance').touch()
            (global_state / 'maintenance-operation.json').write_text(json.dumps({
                'sha': SHA, 'epoch': 'target-fixture', 'services': ['payment-service'], 'phase': 'active'}))
            bootstrap = subprocess.run([*command, 'deploy', 'bootstrap'], env=env, capture_output=True, text=True, timeout=90)
            assert bootstrap.returncode == 0 and 'BOOTSTRAP_OK' in bootstrap.stdout, bootstrap.stdout + bootstrap.stderr
            assert (state / 'current').read_text() == k6_current
            assert live('Deployment')['spec']['replicas'] == 1
            result = run({'PG_WRITE_POOL_SIZE': '8'})
            assert result.returncode == 0, result.stdout + result.stderr
            assert live('Deployment')['spec']['replicas'] == 3
            (root / 'state/maintenance').unlink()
            (global_state / 'maintenance-operation.json').unlink()
            before_secret = live('Secret')
            (state / 'previous').write_text(legacy.name + '\n')
            stale = subprocess.run([*command[:3], legacy_image, SHA, 'rollback'], env=env, capture_output=True, text=True, timeout=90)
            assert stale.returncode and 'CAPACITY_PROFILE_REJECTED' in stale.stderr, stale.stdout + stale.stderr
            assert live('Secret') == before_secret, 'Stale rollback applied an old Secret'
            # Resource-only fallback vẫn ở endpoint epoch mới, không sửa snapshot lịch sử.
            (global_state / 'capacity-profile.env').write_text('K8S_CAPACITY_PROFILE=baseline\n')
            result = run({})
            assert result.returncode == 0, result.stdout + result.stderr
            assert live('Deployment')['spec']['replicas'] == 1
            restored = json.loads((state / (state / 'current').read_text().strip() / 'capacity-profile.json').read_text())
            assert restored['name'] == 'baseline' and restored['datastoreEpoch'] == 'target-fixture'
        finally:
            server.shutdown()
    print('Payment routing fixtures passed: PG keys, one-Pod profile, capacity bootstrap/final, epoch fencing and old/new snapshot rollback.')


def booking_fixture(root, bash, env, scripts, deployment, config):
    env = dict(env, APP_ROOT=root.as_posix())
    for name in ('state/k8s', 'api', 'env'):
        (root / name).mkdir(parents=True)
    (root / 'state/k8s/enabled').touch()
    deploy = root / 'releases' / SHA / 'deploy'
    app = deploy / 'k8s/booking-service'
    app.mkdir(parents=True)
    shutil.copytree(scripts, deploy / 'scripts')
    memory = root / 'meminfo'
    memory.write_text('MemAvailable: 4096000 kB\n')
    migration = deploy / 'scripts/migrate-k8s-discovery.py'
    migration.write_text(migration.read_text(encoding='utf-8')
                         .replace("Path('/proc/meminfo')", f'Path({memory.as_posix()!r})')
                         .replace("['kubectl', '-n', NAMESPACE, *args]", f"[{sys.executable!r}, {Path(__file__).resolve().as_posix()!r}, '--kubectl', '-n', NAMESPACE, *args]"), encoding='utf-8')
    examples = deploy / 'k8s/examples'
    examples.mkdir()
    shutil.copyfile(SCRIPT.parents[1] / 'k8s/examples/booking-service.secret.env.example', examples / 'booking-service.secret.env.example')
    manifest = json.loads(json.dumps(deployment).replace('payment-service', 'booking-service'))
    manifest['metadata'].update(name='booking-service', namespace='flash-ticket')
    manifest['spec'].pop('replicas', None)
    manifest['spec'].update(strategy={'type': 'RollingUpdate', 'rollingUpdate': {'maxUnavailable': 0, 'maxSurge': 1}}, minReadySeconds=75)
    spec = manifest['spec']['template']['spec']
    spec['containers'][0].update(name='booking-service', ports=[{'containerPort': 8082}], envFrom=[
        {'configMapRef': {'name': 'booking-service-config'}}, {'secretRef': {'name': 'booking-service-secret'}}])
    selector = {'matchLabels': {'app.kubernetes.io/name': 'booking-service'}}
    spec.update(terminationGracePeriodSeconds=180, affinity={'podAntiAffinity': {'requiredDuringSchedulingIgnoredDuringExecution': [
        {'labelSelector': selector, 'namespaces': ['flash-ticket'], 'topologyKey': 'kubernetes.io/hostname'}]}})
    (root / 'desired').write_text('2')
    hpa = {'apiVersion': 'autoscaling/v2', 'kind': 'HorizontalPodAutoscaler',
           'metadata': {'name': 'booking-service', 'namespace': 'flash-ticket'},
           'spec': {'scaleTargetRef': {'apiVersion': 'apps/v1', 'kind': 'Deployment', 'name': 'booking-service'}, 'minReplicas': 1, 'maxReplicas': 1}}
    pdb = {'apiVersion': 'policy/v1', 'kind': 'PodDisruptionBudget', 'metadata': {'name': 'booking-service', 'namespace': 'flash-ticket'},
           'spec': {'minAvailable': 1, 'selector': selector}}
    config = {'apiVersion': 'v1', 'kind': 'ConfigMap', 'metadata': {'name': 'booking-service-config', 'namespace': 'flash-ticket'}, 'data': {'BOOKING_DDL_AUTO': 'none'}}
    documents = {'deployment': manifest, 'configmap': config, 'service': {'apiVersion': 'v1', 'kind': 'Service', 'metadata': {'name': 'booking-service', 'namespace': 'flash-ticket'}}, 'hpa': hpa, 'pdb': pdb}
    for name, document in documents.items():
        (app / (name + '.yaml')).write_text(json.dumps(document))
    env_file = root / 'env/booking-service.env'
    state = root / 'state/k8s/booking-service'
    state.mkdir()
    business = {'REDIS_PASSWORD': 'fixture-booking-redis', 'RABBITMQ_PASSWORD': 'fixture-booking-broker', 'INTERNAL_SERVICE_CLIENT_SECRET': 'fixture-booking-client'}
    database = {'PG_RW_HOST': 'writer.fixture', 'PG_RO_HOST': 'reader.fixture', 'PG_DB': 'booking_db', 'PG_USER': 'booking_fixture', 'PG_PASSWORD': 'fixture-booking-password'}
    new_image = REPOSITORY.replace('payment-service', 'booking-service') + 'b' * 64
    old_image = REPOSITORY.replace('payment-service', 'booking-service') + 'c' * 64
    command = [bash, SCRIPT.as_posix(), 'booking-service', new_image, SHA]
    legacy = state / ('1700000000-' + SHA[:12] + '-777')
    legacy.mkdir()
    for name, original in documents.items():
        doc = json.loads(json.dumps(original))
        if name == 'deployment':
            doc['spec']['template']['metadata'].setdefault('annotations', {})['flash-ticket/release'] = legacy.name
            doc['spec']['template']['spec']['containers'][0]['image'] = old_image
        if name == 'hpa':
            doc['spec'].update(minReplicas=2, maxReplicas=2)
        if name == 'configmap':
            doc['data'].update(BOOKING_DB_URL='jdbc:postgresql://old.fixture:5432/booking_db', BOOKING_DB_USERNAME='legacy_booking')
        (legacy / (name + '.json')).write_text(json.dumps(doc))
    old_secret = {'apiVersion': 'v1', 'kind': 'Secret', 'metadata': {'name': 'booking-service-secret', 'namespace': 'flash-ticket'}, 'type': 'Opaque',
                  'data': {key: base64.b64encode(value.encode()).decode() for key, value in {**business, 'BOOKING_DB_PASSWORD': 'legacy-booking-password'}.items()}}
    (legacy / 'secret-env.json').write_text(json.dumps(old_secret))
    (legacy / 'image').write_text(old_image + '\n')
    (legacy / 'writer-baseline').write_text(legacy.name + '\n')
    preserved = {p.name: p.read_bytes() for p in legacy.iterdir()}
    (state / 'current').write_text(legacy.name + '\n')
    (root / 'state/k8s/booking-service.current').write_text(old_image + '\n')

    def run(values, mode='deploy'):
        env_file.write_text(''.join(f'{key}={value}\n' for key, value in {**business, **database, **values}.items()), encoding='utf-8')
        result = subprocess.run([*command, mode], env=env, capture_output=True, text=True, timeout=90)
        assert not any(value in result.stdout + result.stderr for value in ('fixture-booking-password', 'legacy-booking-password', 'fixture-booking-broker'))
        return result

    def live(kind):
        return json.loads((root / 'api' / (kind + '.json')).read_text())

    def reject(values, marker, mode='deploy'):
        before = {p.name: p.read_bytes() for p in (root / 'api').glob('*.json')}
        pointers = {str(p.relative_to(root)): p.read_bytes() for p in (state / 'current', state / 'previous', root / 'state/k8s/booking-service.current') if p.exists()}
        result = run(values, mode)
        assert result.returncode and marker in result.stderr, 'Expected ' + marker + ': ' + result.stdout + result.stderr
        assert before == {p.name: p.read_bytes() for p in (root / 'api').glob('*.json')}
        assert pointers == {name: (root / name).read_bytes() for name in pointers}

    with http.server.ThreadingHTTPServer(('127.0.0.1', 0), Registry) as server:
        server.fixture_root = root
        server.registry_requests = 0
        (root / 'port').write_text(str(server.server_port))
        threading.Thread(target=server.serve_forever, daemon=True).start()
        try:
            result = run({})
            assert result.returncode == 0, 'BOOKING_PG_FORWARD_REJECTED: ' + result.stdout + result.stderr
            modern = (state / 'current').read_text().strip()
            snapshot = state / modern
            contract = json.loads((snapshot / 'booking-database-contract.json').read_text())
            assert contract == {'format': 'booking-tx-ro-v1', 'image': new_image, 'sourceSha': SHA}
            assert not (snapshot / 'writer-baseline').exists()
            assert live('HorizontalPodAutoscaler')['spec']['minReplicas'] == live('HorizontalPodAutoscaler')['spec']['maxReplicas'] == 1
            assert live('PodDisruptionBudget')['spec'] == pdb['spec']
            assert 'PG_PASSWORD' in live('Secret')['data'] and 'BOOKING_DB_URL' not in live('ConfigMap')['data']
            assert (state / 'previous').read_text().strip() == legacy.name
            for key in database:
                reject({key: ''}, 'MISSING_SECRET_KEYS')
            for key, ceiling in (('PG_WRITE_POOL_SIZE', 5), ('PG_READ_POOL_SIZE', 2)):
                for value in ('0', '-1', 'text', str(ceiling + 1)):
                    reject({key: value}, 'INVALID_BOOKING_DB_POOL')
            for key, value in (('PG_RW_HOST', 'jdbc:postgresql://wrong'), ('PG_RO_HOST', 'writer.fixture'), ('PG_DB', 'booking/db'), ('PG_USER', 'bad user')):
                reject({key: value}, 'INVALID_BOOKING_DB_ENDPOINT')
            for key in ('BOOKING_DB_URL', 'BOOKING_DB_USERNAME', 'BOOKING_DB_PASSWORD', 'BOOKING_SALES_CHART_REPLICA_ENABLED', 'booking.sales-event-report-replica.enabled'):
                reject({key: 'true'}, 'RETIRED_BOOKING_DB_KEYS')
            reject({'app.db.read.jdbc-url': 'override'}, 'INVALID_BOOKING_DB_SOURCE')
            for key in ('BOOKING_AVAILABILITY_CACHE_TTL', 'BOOKING_BUYER_ORDERS_CACHE_TTL', 'BOOKING_SALES_STATISTICS_CACHE_TTL', 'BOOKING_SALES_SUMMARY_CACHE_TTL'):
                reject({key: 'PT24H'}, 'INVALID_BOOKING_CACHE_POLICY')
            reject({'BOOKING_BUYER_ORDERS_CACHE_KEY_PREFIX': 'old:v2:'}, 'INVALID_BOOKING_CACHE_POLICY')
            mutations = [
                ('configmap', lambda d: d['data'].update(PG_RW_HOST='override')),
                ('configmap', lambda d: d['data'].update(BOOKING_DDL_AUTO='update')),
                ('configmap', lambda d: d['data'].update(SPRING_APPLICATION_JSON='{"app":{"db":{"read":{"jdbc-url":"override"}}}}')),
                ('configmap', lambda d: d['data'].update(SPRING_APPLICATION_JSON='{"spring":{"jpa":{"properties":{"hibernate":{"default_schema":"other"}}}}}')),
                ('configmap', lambda d: d['data'].update(SPRING_APPLICATION_JSON='{"booking":{"buyer-orders-cache":{"ttl":"PT24H"}}}')),
                ('deployment', lambda d: d['spec']['template']['spec']['containers'][0].setdefault('env', []).append({'name': 'SPRING_APPLICATION_JSON', 'value': '{"app.db.read.jdbc-url":"override"}'})),
                ('deployment', lambda d: d['spec']['template']['spec']['containers'][0].setdefault('env', []).append({'name': 'JAVA_TOOL_OPTIONS', 'value': '-Dspring.datasource.url=override'})),
                ('deployment', lambda d: d['spec']['template']['spec']['containers'][0]['envFrom'].append({'secretRef': {'name': 'other'}})),
                ('deployment', lambda d: d['spec']['template']['spec']['containers'][0].update(args=['--app.db.read.jdbc-url=override'])),
            ]
            for name, change in mutations:
                path = app / (name + '.yaml')
                original = path.read_bytes()
                doc = json.loads(original)
                change(doc)
                path.write_text(json.dumps(doc))
                try:
                    reject({}, 'INVALID_BOOKING_DB_SOURCE')
                finally:
                    path.write_bytes(original)
            for wrong in ((0, 0), (1, 2), (2, 2)):
                doc = json.loads(json.dumps(hpa))
                doc['spec'].update(minReplicas=wrong[0], maxReplicas=wrong[1])
                (app / 'hpa.yaml').write_text(json.dumps(doc))
                try:
                    reject({}, 'INVALID_BOOKING_POD_HA')
                finally:
                    (app / 'hpa.yaml').write_text(json.dumps(hpa))
            # Actual workflow guard and env-write block, with a fake SSH executing locally.
            workflow = (SCRIPT.parents[2] / '.github/workflows/_deploy-service.yml').read_text(encoding='utf-8')
            block = workflow.split('          # BOOKING_DATABASE_PRE_ENV_BEGIN\n', 1)[1].split('          # BOOKING_DATABASE_ENV_END\n', 1)[0]
            block = '\n'.join(line[10:] if line.startswith('          ') else line for line in block.splitlines())
            prefix = 'set -euo pipefail\nopts=(); dest=fixture\nssh() { printf "%s\\n" "${@: -1}" >> "$APP_ROOT/ssh-commands.log"; bash -c "${@: -1}"; }\n'
            guard_env = dict(env, SERVICE='booking-service', RUNTIME='k8s', KIND='maven', MODE='recreate', ENV_SECRET='fixture-env-replacement', image=new_image)
            def pre_env(success):
                env_file.write_text('ENV_SENTINEL\n')
                calls = root / 'ssh-commands.log'
                calls.unlink(missing_ok=True)
                checked = subprocess.run([bash, '-c', prefix + block], env=guard_env, capture_output=True, text=True, timeout=20)
                assert (checked.returncode == 0) == success, checked.stdout + checked.stderr
                assert env_file.read_text() == ('fixture-env-replacement\n' if success else 'ENV_SENTINEL\n')
                assert ('cat >' in calls.read_text()) == success, 'RECREATE_WROTE_ENV_BEFORE_GUARD'
                assert 'fixture-env-replacement' not in checked.stdout + checked.stderr
            pre_env(True)
            for change in (lambda d: d.update(format='legacy'), lambda d: d.update(sourceSha='bad'), lambda d: d.update(image=old_image)):
                path = snapshot / 'booking-database-contract.json'
                original = path.read_bytes()
                doc = json.loads(original)
                change(doc)
                path.write_text(json.dumps(doc))
                try:
                    pre_env(False)
                    reject({}, 'BOOKING_DATABASE_REBUILD_REQUIRED', 'recreate')
                finally:
                    path.write_bytes(original)
            path = snapshot / 'booking-database-contract.json'
            original = path.read_bytes()
            path.unlink()
            try:
                pre_env(False)
                reject({}, 'BOOKING_DATABASE_REBUILD_REQUIRED', 'recreate')
                (state / 'previous').write_text(modern + '\n')
                reject({}, 'BOOKING_DATABASE_REBUILD_REQUIRED', 'rollback')
            finally:
                path.write_bytes(original)
            # Recreate giữ SHA build từ contract, không đổi sang SHA source render hiện tại.
            contract_path = snapshot / 'booking-database-contract.json'
            saved = json.loads(contract_path.read_text())
            saved['sourceSha'] = 'd' * 40
            contract_path.write_text(json.dumps(saved))
            assert run({}, 'recreate').returncode == 0
            latest = state / (state / 'current').read_text().strip()
            assert json.loads((latest / 'booking-database-contract.json').read_text())['sourceSha'] == 'd' * 40
            command[3] = old_image
            reject({}, 'BOOKING_DATABASE_REBUILD_REQUIRED', 'recreate')
            command[3] = new_image
            check_source = SCRIPT.read_text(encoding='utf-8').split(
                '    if python3 - "$revision" "$service" "$capacity_helper" 2>"$revision/rollout-check.error" <<\'PY\'\n', 1)[1].split('\nPY\n', 1)[0]
            for name, change, marker in (
                ('hpa-live.json', lambda d: d['spec'].update(minReplicas=2, maxReplicas=2), 'BOOKING_HA_REPLICA_COUNT_MISMATCH'),
                ('pdb-live.json', lambda d: d['spec'].update(minAvailable=0), 'BOOKING_HA_PDB_MISMATCH'),
                ('live-pods.json', lambda d: d['items'][0]['spec'].pop('nodeName', None), 'BOOKING_HA_NODE_PLACEMENT_MISMATCH'),
                ('live-deployment.json', lambda d: d['spec'].update(replicas=0), 'REPLICA_COUNT_MISMATCH'),
            ):
                path = latest / name
                original = path.read_bytes()
                doc = json.loads(original)
                change(doc)
                path.write_text(json.dumps(doc))
                try:
                    checked = subprocess.run([sys.executable, '-I', '-c', check_source, str(latest), 'booking-service', str(SCRIPT.parent / 'k6-capacity-profile.py')], capture_output=True, text=True, timeout=15)
                    assert checked.returncode and marker in checked.stderr, checked.stdout + checked.stderr
                finally:
                    path.write_bytes(original)
            # Live-only node pinning must be cleared, or reject before waiting and restore.
            doc = live('Deployment')
            pin = {'requiredDuringSchedulingIgnoredDuringExecution': {'nodeSelectorTerms': []}}
            doc['spec']['template']['spec'].setdefault('affinity', {})['nodeAffinity'] = pin
            (root / 'api/Deployment.json').write_text(json.dumps(doc))
            assert run({}).returncode == 0
            assert not live('Deployment')['spec']['template']['spec'].get('affinity', {})
            stable = (state / 'current').read_text().strip()
            old = live('Secret')
            doc = live('Deployment')
            doc['spec']['template']['spec'].setdefault('affinity', {})['nodeAffinity'] = pin
            (root / 'api/Deployment.json').write_text(json.dumps(doc))
            (root / 'keep-booking-pinning-once').touch()
            result = run({})
            assert result.returncode and 'BOOKING_HA_NODE_PINNING_PRESENT' in result.stderr
            assert 'RESTORED_PREVIOUS' in result.stderr and not (root / 'rollout-waited-with-pinning').exists()
            assert (state / 'current').read_text().strip() == stable and live('Secret') == old
            (root / 'fail-once').touch()
            result = run({})
            assert result.returncode and 'RESTORED_PREVIOUS' in result.stderr
            assert (state / 'current').read_text().strip() == stable and live('Secret') == old
            # Two distinct image/config formats; rollback never reads current env-file.
            (state / 'previous').write_text(legacy.name + '\n')
            command[3] = old_image
            assert run({}, 'rollback').returncode == 0
            assert live('Secret') == old_secret
            assert live('Deployment')['spec']['template']['spec']['containers'][0]['image'] == old_image
            assert live('HorizontalPodAutoscaler')['spec']['minReplicas'] == 2
            guard_env['image'] = old_image
            pre_env(False)
            reject({}, 'BOOKING_DATABASE_REBUILD_REQUIRED', 'recreate')
            command[3] = new_image
            (root / 'fail-once').touch()
            result = run({})
            assert result.returncode and 'RESTORED_PREVIOUS' in result.stderr
            assert live('Secret') == old_secret and (state / 'current').read_text().strip() == legacy.name
            assert run({}).returncode == 0
            new_revision = (state / 'current').read_text().strip()
            command[3] = old_image
            assert run({}, 'rollback').returncode == 0
            command[3] = new_image
            env_file.unlink()
            result = subprocess.run([*command, 'rollback'], env=env, capture_output=True, text=True, timeout=90)
            assert result.returncode == 0, result.stdout + result.stderr
            assert (state / 'current').read_text().strip() == new_revision
            assert preserved == {name: (legacy / name).read_bytes() for name in preserved}, 'LEGACY_BOOKING_SNAPSHOT_MUTATED'
            # Legacy absence of PDB and historical placement remain rollback-only.
            no_pdb = state / ('1700000001-' + SHA[:12] + '-778')
            shutil.copytree(legacy, no_pdb)
            (no_pdb / 'pdb.json').unlink()
            doc = json.loads((no_pdb / 'deployment.json').read_text())
            doc['spec']['template']['metadata']['annotations']['flash-ticket/release'] = no_pdb.name
            doc['spec']['template']['spec']['affinity'] = {'nodeAffinity': pin}
            (no_pdb / 'deployment.json').write_text(json.dumps(doc))
            old_hpa = json.loads((no_pdb / 'hpa.json').read_text())
            old_hpa['spec'].update(minReplicas=1, maxReplicas=2)
            (no_pdb / 'hpa.json').write_text(json.dumps(old_hpa))
            (state / 'previous').write_text(no_pdb.name + '\n')
            command[3] = old_image
            result = run({}, 'rollback')
            assert result.returncode == 0, result.stdout + result.stderr
            assert not (root / 'api/PodDisruptionBudget.json').exists()
            assert live('Deployment')['spec']['template']['spec']['affinity'] == {'nodeAffinity': pin}
            # K6 adaptive HPA phải giữ desired đang chịu tải, không reset về min.
            shutil.copytree(SCRIPT.parents[1] / 'k8s/profiles', deploy / 'k8s/profiles')
            global_state = root / 'state/k8s'
            (global_state / 'capacity-profile.env').write_text('K8S_CAPACITY_PROFILE=k6-full-flow\n')
            (global_state / 'datastore-epoch.json').write_text(json.dumps({
                'epoch': 'target-fixture', 'endpoints': {'PG_RW_HOST': 'writer.fixture', 'PG_RO_HOST': 'reader.fixture'}}))
            command[3] = new_image
            for desired_count in (5, 7):
                (root / 'desired').write_text(str(desired_count))
                result = run({'PG_WRITE_POOL_SIZE': '6', 'PG_READ_POOL_SIZE': '2'})
                assert result.returncode == 0, 'BOOKING_ADAPTIVE_REJECTED: ' + result.stdout + result.stderr
                assert live('Deployment')['spec']['replicas'] == desired_count
                actual_hpa = live('HorizontalPodAutoscaler')['spec']
                assert (actual_hpa['minReplicas'], actual_hpa['maxReplicas']) == (2, 7)
                latest = state / (state / 'current').read_text().strip()
                profile = json.loads((latest / 'capacity-profile.json').read_text())
                assert profile['version'] == 2 and profile['maxReplicas'] == 7
                assert base64.b64decode(live('Secret')['data']['PG_WRITE_POOL_SIZE']) == b'6'
        finally:
            server.shutdown()
    print('Booking fixtures passed: PG contract, adaptive HPA/replica ownership, source guards and old/new rollback.')


def event_fixture(root, bash, env, scripts, deployment, config):
    env = dict(env, APP_ROOT=root.as_posix())
    for name in ('state/k8s', 'api', 'env'):
        (root / name).mkdir(parents=True)
    (root / 'state/k8s/enabled').touch()
    (root / 'desired').write_text('1')
    deploy = root / 'releases' / SHA / 'deploy'
    app = deploy / 'k8s/event-service'
    app.mkdir(parents=True)
    shutil.copytree(scripts, deploy / 'scripts')
    # Chỉ bản migration trong temp fixture đọc memory giả; không kiểm capacity host Windows.
    memory = root / 'meminfo'
    memory.write_text('MemAvailable: 4096000 kB\n')
    migration = deploy / 'scripts/migrate-k8s-discovery.py'
    migration.write_text(migration.read_text(encoding='utf-8')
                         .replace("Path('/proc/meminfo')", f'Path({memory.as_posix()!r})')
                         .replace("['kubectl', '-n', NAMESPACE, *args]", f"[{sys.executable!r}, {Path(__file__).resolve().as_posix()!r}, '--kubectl', '-n', NAMESPACE, *args]"), encoding='utf-8')
    examples = deploy / 'k8s/examples'
    examples.mkdir()
    shutil.copyfile(SCRIPT.parents[1] / 'k8s/examples/event-service.secret.env.example', examples / 'event-service.secret.env.example')
    manifest = json.loads(json.dumps(deployment).replace('payment-service', 'event-service'))
    manifest['metadata'].update(name='event-service', namespace='flash-ticket')
    manifest['spec'].pop('replicas', None)
    manifest['spec'].update(selector={'matchLabels': {'app.kubernetes.io/name': 'event-service'}},
                            strategy={'type': 'RollingUpdate', 'rollingUpdate': {'maxUnavailable': 0, 'maxSurge': 1}}, minReadySeconds=75)
    manifest['spec']['template']['metadata']['labels'] = {'app.kubernetes.io/name': 'event-service'}
    pod = manifest['spec']['template']['spec']
    pod.pop('nodeName', None)
    pod.pop('nodeSelector', None)
    pod.update(terminationGracePeriodSeconds=180, affinity={'podAntiAffinity': {'requiredDuringSchedulingIgnoredDuringExecution': [{
        'labelSelector': {'matchLabels': {'app.kubernetes.io/name': 'event-service'}},
        'namespaces': ['flash-ticket'], 'topologyKey': 'kubernetes.io/hostname'}]}})
    pod['containers'][0].update(name='event-service', ports=[{'containerPort': 8086}], envFrom=[
        {'configMapRef': {'name': 'event-service-config'}}, {'secretRef': {'name': 'event-service-secret'}}])
    hpa = {'apiVersion': 'autoscaling/v2', 'kind': 'HorizontalPodAutoscaler', 'metadata': {'name': 'event-service', 'namespace': 'flash-ticket'},
           'spec': {'scaleTargetRef': {'apiVersion': 'apps/v1', 'kind': 'Deployment', 'name': 'event-service'}, 'minReplicas': 1, 'maxReplicas': 1}}
    settings = {'management': {'endpoint': {'health': {'group': {'readiness': {'include': ['readinessState', 'db']}, 'liveness': {'include': ['livenessState']}}}}}}
    config = {'apiVersion': 'v1', 'kind': 'ConfigMap', 'metadata': {'name': 'event-service-config', 'namespace': 'flash-ticket'},
              'data': {'SPRING_APPLICATION_JSON': json.dumps(settings)}}
    service = {'apiVersion': 'v1', 'kind': 'Service', 'metadata': {'name': 'event-service', 'namespace': 'flash-ticket'}}
    for name, doc in [('deployment', manifest), ('configmap', config), ('hpa', hpa), ('service', service)]:
        (app / (name + '.yaml')).write_text(json.dumps(doc))
    state = root / 'state/k8s/event-service'
    env_file = root / 'env/event-service.env'
    pg = {'PG_RW_HOST': 'writer.fixture', 'PG_RO_HOST': 'reader.fixture', 'PG_DB': 'event_db',
          'PG_USER': 'fixture-event-account', 'PG_PASSWORD': 'fixture-event-password',
          'PG_WRITE_POOL_SIZE': '5', 'PG_READ_POOL_SIZE': '2'}
    command = [bash, SCRIPT.as_posix(), 'event-service', REPOSITORY.replace('payment-service', 'event-service') + 'e' * 64, SHA]
    state.mkdir(parents=True)
    # Snapshot lịch sử dùng schema cũ literal, không render từ Secret example PG_* mới.
    legacy = '1795860000-aaaaaaaaaaaa-1000'
    legacy_image = command[3].split('@')[0] + '@sha256:' + 'd' * 64
    old_config = json.loads(json.dumps(config))
    old_config['data'].update(EVENT_DB_URL='jdbc:postgresql://writer.fixture:5432/event_db', EVENT_DB_USERNAME='fixture-event-owner')
    for name, reader_on in ((legacy, False), ('1795860001-aaaaaaaaaaaa-1001', True)):
        revision = state / name
        revision.mkdir()
        old_deployment = json.loads(json.dumps(manifest))
        old_deployment['spec']['template']['metadata']['annotations'] = {'flash-ticket/release': name}
        old_deployment['spec']['template']['spec']['containers'][0]['image'] = legacy_image
        old_secret = {'EVENT_DB_PASSWORD': 'fixture-legacy-password', 'RABBITMQ_PASSWORD': 'fixture-event-broker',
                      'INTERNAL_SERVICE_CLIENT_SECRET': 'fixture-event-client', 'EVENT_READ_REPLICA_ENABLED': str(reader_on).lower()}
        if reader_on:
            old_secret.update({'EVENT_READ_REPLICA_' + k: v for k, v in {
                'URL': 'jdbc:postgresql://reader.fixture:5432/event_db?sslmode=require&targetServerType=secondary&connectTimeout=5&socketTimeout=5',
                'USERNAME': 'fixture-event-reader', 'PASSWORD': 'fixture-legacy-reader-password',
                'PROBE_INTERVAL': '2s', 'MAX_SAMPLE_AGE': '5s', 'PROBE_QUERY_TIMEOUT': '2', 'TRANSACTION_TIMEOUT': '5'}.items()})
        secret = {'apiVersion': 'v1', 'kind': 'Secret', 'metadata': {'name': 'event-service-secret', 'namespace': 'flash-ticket'},
                  'type': 'Opaque', 'data': {k: base64.b64encode(v.encode()).decode() for k, v in old_secret.items()}}
        documents = {'deployment': old_deployment, 'configmap': old_config, 'hpa': hpa, 'service': service, 'secret-env': secret}
        (revision / 'image').write_text(legacy_image + '\n')
        for file, doc in documents.items():
            (revision / (file + '.json')).write_text(json.dumps(doc))
            if not reader_on:
                (root / 'api' / (doc['kind'] + '.json')).write_text(json.dumps(doc))
        if reader_on:
            (revision / 'writer-baseline').write_text(legacy + '\n')
    (state / 'current').write_text(legacy + '\n')
    (root / 'state/k8s/event-service.current').write_text(legacy_image + '\n')
    immutable = {str(p.relative_to(state)): p.read_bytes() for name in (legacy, '1795860001-aaaaaaaaaaaa-1001')
                 for p in (state / name).iterdir() if p.name in ('image', 'deployment.json', 'configmap.json', 'hpa.json', 'service.json', 'secret-env.json', 'writer-baseline')}

    # Giá trị giả lập theo Secret template hiện tại; snapshot lịch sử phía trên giữ nguyên schema cũ.
    redis = {'EVENT_REDIS_HOST': 'redis.fixture', 'EVENT_REDIS_PORT': '6379',
             'EVENT_REDIS_USERNAME': 'fixture-event-cache', 'EVENT_REDIS_PASSWORD': 'fixture-event-redis',
             'EVENT_PUBLIC_CACHE_KEY_PREFIX': 'flash-ticket:fixture:event:public:v1:'}

    def run(values, mode='deploy'):
        env_file.write_text('RABBITMQ_PASSWORD=fixture-event-broker\nINTERNAL_SERVICE_CLIENT_SECRET=fixture-event-client\n'
                            + ''.join(f'{k}={v}\n' for k, v in {**redis, **values}.items()), encoding='utf-8')
        result = subprocess.run([*command, mode], env=env, capture_output=True, text=True, timeout=90)
        assert not any(v in result.stdout + result.stderr for v in ('fixture-event-password', 'fixture-legacy-password', 'fixture-legacy-reader-password', 'fixture-event-redis'))
        return result

    def live(kind):
        return json.loads((root / 'api' / (kind + '.json')).read_text())

    def reject(values, marker):
        before = {p.name: p.read_bytes() for p in (root / 'api').glob('*.json')}
        pointers = {p.name: p.read_bytes() for p in state.glob('*') if p.is_file()}
        result = run(values)
        assert result.returncode and marker in result.stderr, result.stdout + result.stderr
        assert before == {p.name: p.read_bytes() for p in (root / 'api').glob('*.json')}
        assert pointers == {p.name: p.read_bytes() for p in state.glob('*') if p.is_file()}

    with http.server.ThreadingHTTPServer(('127.0.0.1', 0), Registry) as server:
        server.fixture_root = root
        server.registry_requests = 0
        (root / 'port').write_text(str(server.server_port))
        threading.Thread(target=server.serve_forever, daemon=True).start()
        try:
            # Lần migrate đầu lỗi rollout phải phục hồi đúng old image + old Secret, không chỉ đổi image.
            (root / 'fail-once').touch()
            result = run(pg)
            assert result.returncode and 'RESTORED_PREVIOUS' in result.stderr, result.stdout + result.stderr
            assert (state / 'current').read_text().strip() == legacy
            assert live('Deployment')['spec']['template']['spec']['containers'][0]['image'] == legacy_image
            assert 'EVENT_DB_PASSWORD' in live('Secret')['data'] and 'PG_PASSWORD' not in live('Secret')['data']
            result = run(pg)
            assert result.returncode == 0, 'EVENT_PG_MIGRATION_REJECTED: ' + result.stdout + result.stderr
            modern = (state / 'current').read_text().strip()
            assert (state / 'previous').read_text().strip() == legacy
            assert live('Deployment')['spec']['template']['spec']['containers'][0]['image'] == command[3]
            assert set(pg).issubset(live('Secret')['data']) and 'EVENT_DB_PASSWORD' not in live('Secret')['data']
            assert all(base64.b64decode(live('Secret')['data'][key]).decode() == value for key, value in redis.items()), 'EVENT_REDIS_KEYS_NOT_RENDERED'
            for key in redis:
                reject(dict(pg, **{key: ''}), 'MISSING_SECRET_KEYS ' + key)
            assert live('Deployment')['spec']['strategy']['rollingUpdate'] == {'maxUnavailable': 0, 'maxSurge': '100%'}
            assert not live('Deployment')['spec']['template']['spec'].get('affinity', {}).get('podAntiAffinity')
            assert not (state / modern / 'writer-baseline').exists()
            assert not (root / 'api/PodDisruptionBudget.json').exists()
            assert live('HorizontalPodAutoscaler')['spec']['maxReplicas'] == 1
            for key in pg:
                reject(dict(pg, **{key: ''}), 'MISSING_SECRET_KEYS')
            for key, value in [('PG_WRITE_POOL_SIZE', '0'), ('PG_READ_POOL_SIZE', '3'), ('PG_WRITE_POOL_SIZE', '6'),
                               ('PG_READ_POOL_SIZE', '1.5'), ('PG_RW_HOST', 'user@writer.fixture'),
                               ('PG_RO_HOST', 'reader.fixture:5432'), ('PG_RO_HOST', 'writer.fixture'), ('PG_DB', 'event_db?sslmode=disable')]:
                reject(dict(pg, **{key: value}), 'INVALID_EVENT_DB_POOL' if 'POOL' in key else 'INVALID_EVENT_DB_ENDPOINT')
            for key in ('EVENT_DB_PASSWORD', 'EVENT_DB_URL', 'EVENT_DB_USERNAME', 'EVENT_READ_REPLICA_ENABLED', 'EVENT_READ_REPLICA_URL', 'SPRING_DATASOURCE_URL'):
                reject(dict(pg, **{key: 'retired'}), 'RETIRED_EVENT_DB_KEYS')
            live_path = root / 'api/Deployment.json'
            clean_live = live_path.read_bytes()
            pinned = json.loads(clean_live)
            pinned['spec']['template']['spec'].setdefault('affinity', {})['nodeAffinity'] = {'requiredDuringSchedulingIgnoredDuringExecution': {'nodeSelectorTerms': []}}
            live_path.write_text(json.dumps(pinned))
            try:
                reject(pg, 'EVENT_NODE_PINNING_PRESENT')
            finally:
                live_path.write_bytes(clean_live)
            unmanaged = root / 'api/PodDisruptionBudget.json'
            unmanaged.write_text('{"kind":"PodDisruptionBudget","metadata":{"name":"event-service"}}')
            try:
                reject(pg, 'EVENT_UNMANAGED_PDB_PRESENT')
            finally:
                unmanaged.unlink()
            for file, change, marker in [
                ('hpa', lambda d: d['spec'].update(maxReplicas=2), 'INVALID_EVENT_RECOVERY_PROFILE'),
                ('deployment', lambda d: d['spec']['template']['spec'].update(nodeName='fixed'), 'INVALID_EVENT_RECOVERY_PROFILE'),
                ('deployment', lambda d: d['spec']['template']['spec'].setdefault('affinity', {}).update(podAntiAffinity={'requiredDuringSchedulingIgnoredDuringExecution': [{'labelSelector': {'matchLabels': {'app.kubernetes.io/name': 'other'}}}]}), 'CAPACITY_RENDER_REJECTED'),
                ('configmap', lambda d: d['data'].update(PG_PASSWORD='inline'), 'INVALID_EVENT_DB_SOURCE'),
                ('configmap', lambda d: d['data'].update(EVENT_READ_REPLICA_ENABLED='false'), 'INVALID_EVENT_DB_SOURCE'),
                ('configmap', lambda d: d['data'].update(SPRING_APPLICATION_JSON='{"app":{"db":{"read":{"jdbc-url":"override"}}}}'), 'INVALID_EVENT_DB_SOURCE'),
                ('configmap', lambda d: d['data'].update({'spring.application.json': '{"spring.datasource.url":"override"}'}), 'INVALID_EVENT_DB_SOURCE'),
                ('configmap', lambda d: d['data'].update(SPRING_CONFIG_IMPORT='optional:file:override'), 'INVALID_EVENT_DB_SOURCE'),
                ('deployment', lambda d: d['spec']['template']['spec']['containers'][0].update(env=[{'name': 'PG_PASSWORD', 'valueFrom': {'secretKeyRef': {'name': 'other', 'key': 'password'}}}]), 'INVALID_EVENT_DB_SOURCE'),
                ('deployment', lambda d: d['spec']['template']['spec']['containers'][0].update(args=['--app.db.read.jdbc-url=override']), 'INVALID_EVENT_DB_SOURCE'),
                ('deployment', lambda d: d['spec']['template']['spec']['containers'][0].update(env=[{'name': 'JAVA_TOOL_OPTIONS', 'value': '-DPG_RW_HOST=override'}]), 'INVALID_EVENT_DB_SOURCE'),
                ('deployment', lambda d: d['spec']['template']['spec']['containers'][0]['envFrom'].append({'secretRef': {'name': 'other'}}), 'INVALID_EVENT_DB_SOURCE')]:
                path = app / (file + '.yaml')
                original = path.read_bytes()
                document = json.loads(original)
                change(document)
                path.write_text(json.dumps(document))
                try:
                    reject(pg, marker)
                finally:
                    path.write_bytes(original)
            # previous trỏ revision trước thực tế, kể cả khác digest và Secret.
            command[3] = command[3].split('@')[0] + '@sha256:' + 'f' * 64
            assert run(dict(pg, PG_PASSWORD='fixture-event-password-v2')).returncode == 0
            second = (state / 'current').read_text().strip()
            assert (state / 'previous').read_text().strip() == modern
            (root / 'fail-once').touch()
            result = run(pg)
            assert result.returncode and 'RESTORED_PREVIOUS' in result.stderr
            assert (state / 'current').read_text().strip() == second
            assert base64.b64decode(live('Secret')['data']['PG_PASSWORD']).decode() == 'fixture-event-password-v2'
            assert (state / 'previous').read_text().strip() == second
            # Failure restore chọn revision vừa phục hồi; chọn snapshot modern để kiểm manual rollback khác digest.
            (state / 'previous').write_text(modern + '\n')
            env_file.unlink()
            command[3] = (state / modern / 'image').read_text().strip()
            result = subprocess.run([*command, 'rollback'], env=env, capture_output=True, text=True, timeout=90)
            assert result.returncode == 0, result.stdout + result.stderr
            assert (state / 'current').read_text().strip() == modern
            assert base64.b64decode(live('Secret')['data']['PG_PASSWORD']).decode() == pg['PG_PASSWORD']
            command[3] = legacy_image
            (state / 'previous').write_text(legacy + '\n')
            assert subprocess.run([*command, 'rollback'], env=env, capture_output=True, text=True, timeout=90).returncode == 0
            assert (state / 'current').read_text().strip() == legacy
            assert 'EVENT_DB_PASSWORD' in live('Secret')['data'] and 'PG_PASSWORD' not in live('Secret')['data']
            # Cả snapshot reader-on lịch sử cũng được restore nguyên vẹn, không ép baseline OFF.
            (state / 'previous').write_text('1795860001-aaaaaaaaaaaa-1001\n')
            result = subprocess.run([*command, 'rollback'], env=env, capture_output=True, text=True, timeout=90)
            assert result.returncode == 0, result.stdout + result.stderr
            assert base64.b64decode(live('Secret')['data']['EVENT_READ_REPLICA_ENABLED']) == b'true'
            command[3] = (state / modern / 'image').read_text().strip()
            (state / 'previous').write_text(modern + '\n')
            assert subprocess.run([*command, 'rollback'], env=env, capture_output=True, text=True, timeout=90).returncode == 0
            assert (state / 'current').read_text().strip() == modern
            assert (root / 'state/k8s/event-service.current').read_text().strip() == command[3]
            for name, original in immutable.items():
                assert (state / name).read_bytes() == original
            assert live('Deployment')['spec']['replicas'] == 1
            shutil.copytree(SCRIPT.parents[1] / 'k8s/profiles', deploy / 'k8s/profiles')
            global_state = root / 'state/k8s'
            (global_state / 'capacity-profile.env').write_text('K8S_CAPACITY_PROFILE=k6-full-flow\n')
            (global_state / 'datastore-epoch.json').write_text(json.dumps({
                'epoch': 'target-fixture', 'endpoints': {'PG_RW_HOST': 'writer.fixture', 'PG_RO_HOST': 'reader.fixture'}}))
            capacity_pg = dict(pg, PG_WRITE_POOL_SIZE='2', PG_READ_POOL_SIZE='4')
            # Admission failure must not apply Secrets, touch HPA, wait, or restore the old release.
            before_api = {p.name: p.read_bytes() for p in (root / 'api').glob('*.json')}
            before_pointers = {p.name: p.read_bytes() for p in state.iterdir() if p.is_file()}
            (root / 'kubectl-calls.jsonl').write_text('')
            result = run(capacity_pg)
            assert result.returncode and 'SECONDARY_ACTIVATION_REQUIRED' in result.stderr, result.stdout + result.stderr
            assert 'RESTORED_PREVIOUS' not in result.stderr and 'DEPLOY_FAILED' not in result.stderr
            assert before_api == {p.name: p.read_bytes() for p in (root / 'api').glob('*.json')}
            assert before_pointers == {p.name: p.read_bytes() for p in state.iterdir() if p.is_file()}
            calls = [json.loads(line) for line in (root / 'kubectl-calls.jsonl').read_text().splitlines()]
            assert not any(call[0] in ('apply', 'delete', 'patch', 'rollout', 'exec') for call in calls), calls
            install_activation_fixture(root, global_state)
            result = run(capacity_pg)
            assert result.returncode == 0, 'EVENT_SECONDARY_REJECTED: ' + result.stdout + result.stderr
            first_capacity = state / (state / 'current').read_text().strip()
            assert live('Deployment')['spec']['replicas'] == 4
            pod = live('Deployment')['spec']['template']['spec']
            assert pod['nodeSelector'] == {'flash-ticket.io/secondary-eligible': 'true'}
            assert pod['containers'][0]['resources']['requests'] == {'cpu': '350m', 'memory': '512Mi'}
            (state / 'previous').write_text(first_capacity.name + '\n')
            before_api = {p.name: p.read_bytes() for p in (root / 'api').glob('*.json')}
            before_pointers = {p.name: p.read_bytes() for p in state.iterdir() if p.is_file()}
            (root / 'operations').rename(root / 'operations-held')
            (root / 'kubectl-calls.jsonl').write_text('')
            result = run(capacity_pg, 'rollback')
            assert result.returncode and 'SECONDARY_ACTIVATION_REQUIRED' in result.stderr, result.stdout + result.stderr
            assert 'RESTORED_PREVIOUS' not in result.stderr
            assert before_api == {p.name: p.read_bytes() for p in (root / 'api').glob('*.json')}
            assert before_pointers == {p.name: p.read_bytes() for p in state.iterdir() if p.is_file()}
            calls = [json.loads(line) for line in (root / 'kubectl-calls.jsonl').read_text().splitlines()]
            assert not any(call[0] in ('apply', 'delete', 'patch', 'rollout', 'exec') for call in calls), calls
            (root / 'operations-held').rename(root / 'operations')
            # Snapshot v1 application, cùng datastore epoch: rollback phải nhận live v2 hợp lệ.
            prior = state / ('1796100000-' + SHA[:12] + '-2000')
            shutil.copytree(first_capacity, prior)
            metadata = json.loads((prior / 'capacity-profile.json').read_text())
            metadata.update(version=1)
            for key in ('minReplicas', 'maxReplicas', 'placementMode'):
                metadata.pop(key)
            (prior / 'capacity-profile.json').write_text(json.dumps(metadata))
            document = json.loads((prior / 'deployment.json').read_text())
            document['spec']['template']['metadata']['annotations']['flash-ticket/release'] = prior.name
            previous_pod = document['spec']['template']['spec']
            previous_pod['nodeSelector'] = {'flash-ticket/role': 'application'}
            previous_pod.pop('tolerations', None)
            previous_pod.get('affinity', {}).pop('nodeAffinity', None)
            (prior / 'deployment.json').write_text(json.dumps(document))
            saved_capacity = (prior / 'capacity-profile.json').read_bytes()
            (state / 'previous').write_text(prior.name + '\n')
            # Legacy rollback remains available even after activation evidence disappears.
            operations = root / 'operations'
            operations.rename(root / 'operations-held')
            result = run(capacity_pg, 'rollback')
            (root / 'operations-held').rename(operations)
            assert result.returncode == 0, 'EVENT_SECONDARY_ROLLBACK_REJECTED: ' + result.stdout + result.stderr
            assert live('Deployment')['spec']['template']['spec']['nodeSelector'] == {'flash-ticket/role': 'application'}
            assert (prior / 'capacity-profile.json').read_bytes() == saved_capacity
            assert run(capacity_pg).returncode == 0
            (root / 'fail-once').touch()
            result = run(capacity_pg)
            assert result.returncode and 'RESTORED_PREVIOUS' in result.stderr, result.stdout + result.stderr
            assert live('Deployment')['spec']['template']['spec']['nodeSelector'] == {'flash-ticket.io/secondary-eligible': 'true'}
        finally:
            server.shutdown()
    print('Event fixtures passed: PG routing, strict secondary placement and v1/v2 snapshot rollback.')


def ticket_fixture(root, bash, env, scripts):
    """Run the real deploy script for PG source validation and complete snapshot restores."""
    import yaml
    env = dict(env, APP_ROOT=root.as_posix())
    for name in ('state/k8s', 'api', 'env', 'secrets/ticket-qr'):
        (root / name).mkdir(parents=True)
    (root / 'state/k8s/enabled').touch()
    (root / 'desired').write_text('1')
    deploy = root / 'releases' / SHA / 'deploy'
    app = deploy / 'k8s/ticket-service'
    app.mkdir(parents=True)
    shutil.copytree(scripts, deploy / 'scripts')
    memory = root / 'meminfo'
    memory.write_text('MemAvailable: 4096000 kB\n')
    migration = deploy / 'scripts/migrate-k8s-discovery.py'
    migration.write_text(migration.read_text(encoding='utf-8')
                         .replace("Path('/proc/meminfo')", f'Path({memory.as_posix()!r})')
                         .replace("['kubectl', '-n', NAMESPACE, *args]", f"[{sys.executable!r}, {Path(__file__).resolve().as_posix()!r}, '--kubectl', '-n', NAMESPACE, *args]"), encoding='utf-8')
    examples = deploy / 'k8s/examples'
    examples.mkdir()
    shutil.copyfile(SCRIPT.parents[1] / 'k8s/examples/ticket-service.secret.env.example', examples / 'ticket-service.secret.env.example')
    for name in ('deployment', 'configmap', 'hpa'):
        document = yaml.safe_load((SCRIPT.parents[1] / 'k8s/ticket-service' / (name + '.yaml')).read_text(encoding='utf-8'))
        (app / (name + '.yaml')).write_text(json.dumps(document))
    ring = root / 'secrets/ticket-qr/key-ring.json'
    ring.write_text(json.dumps({'keys': {'v1': base64.b64encode(bytes(32)).decode()}}))
    state = root / 'state/k8s/ticket-service'
    env_file = root / 'env/ticket-service.env'
    business = {'RABBITMQ_PASSWORD': 'fixture-ticket-broker', 'MAIL_USERNAME': 'fixture@example.test',
                'MAIL_PASSWORD': 'fixture-ticket-mail', 'TICKET_MAIL_FROM': 'fixture@example.test',
                'REDIS_PASSWORD': 'fixture-ticket-redis'}
    database = {'PG_RW_HOST': 'writer.fixture', 'PG_RO_HOST': 'reader.fixture', 'PG_DB': 'ticket_db',
                'PG_USER': 'fixture_ticket', 'PG_PASSWORD': 'fixture-ticket-db',
                'PG_WRITE_POOL_SIZE': '3', 'PG_READ_POOL_SIZE': '1'}
    command = [bash, SCRIPT.as_posix(), 'ticket-service', REPOSITORY.replace('payment-service', 'ticket-service') + 'c' * 64, SHA]

    def run(values, mode='deploy'):
        env_file.write_text(''.join(f'{key}={value}\n' for key, value in {**business, **database, **values}.items()), encoding='utf-8')
        result = subprocess.run([*command, mode], env=env, capture_output=True, text=True, timeout=90)
        assert not any(value in result.stdout + result.stderr for value in ('fixture-ticket-db', 'fixture-ticket-broker', 'fixture-ticket-mail', 'legacy-ticket-password', 'fixture-ticket-redis'))
        return result

    def live(kind):
        return json.loads((root / 'api' / (kind + '.json')).read_text())

    def reject(values, marker):
        before = {path.name: path.read_bytes() for path in (root / 'api').glob('*.json')}
        pointers = {path.name: path.read_bytes() for path in state.glob('*') if path.is_file()} if state.exists() else {}
        result = run(values)
        assert result.returncode and marker in result.stderr, 'Expected ' + marker + ': ' + result.stdout + result.stderr
        assert before == {path.name: path.read_bytes() for path in (root / 'api').glob('*.json')}
        assert pointers == {path.name: path.read_bytes() for path in state.glob('*') if path.is_file()}

    with http.server.ThreadingHTTPServer(('127.0.0.1', 0), Registry) as server:
        server.fixture_root = root
        server.registry_requests = 0
        (root / 'port').write_text(str(server.server_port))
        threading.Thread(target=server.serve_forever, daemon=True).start()
        try:
            result = run({})
            assert result.returncode == 0, 'TICKET_PG_FORMAT_REJECTED: ' + result.stdout + result.stderr
            first = (state / 'current').read_text().strip()
            stored = {key: base64.b64decode(value).decode() for key, value in live('Secret-ticket-service-secret')['data'].items()}
            assert all(stored.get(key) == value for key, value in database.items()), 'TICKET_PG_KEYS_NOT_RENDERED'
            assert stored.get('REDIS_PASSWORD') == business['REDIS_PASSWORD'], 'TICKET_REDIS_KEY_NOT_RENDERED'
            redis_config = live('ConfigMap')['data']
            assert redis_config['REDIS_HOST'] == '10.100.1.12' and redis_config['REDIS_PORT'] == '6379'
            assert redis_config['TICKET_BUYER_TICKETS_CACHE_TTL'] == 'PT10S'
            assert redis_config['TICKET_BUYER_TICKETS_CACHE_KEY_PREFIX'] == 'flash-ticket:prod:ticket:buyer-tickets:v1:'
            reject({'REDIS_PASSWORD': ''}, 'MISSING_SECRET_KEYS REDIS_PASSWORD')
            assert not (state / first / 'writer-baseline').exists()
            assert live('HorizontalPodAutoscaler')['spec']['minReplicas'] == live('HorizontalPodAutoscaler')['spec']['maxReplicas'] == 1
            assert not (root / 'api/PodDisruptionBudget.json').exists()
            assert not (state / first / 'service.json').exists()
            original_qr = live('Secret-ticket-qr-key-ring')['data']
            for key in ('PG_RW_HOST', 'PG_RO_HOST', 'PG_DB', 'PG_USER', 'PG_PASSWORD'):
                reject({key: ''}, 'MISSING_SECRET_KEYS')
            for key, excessive in (('PG_WRITE_POOL_SIZE', '6'), ('PG_READ_POOL_SIZE', '3')):
                for value in ('0', '-1', 'invalid', excessive):
                    reject({key: value}, 'INVALID_TICKET_DB_POOL')
            for values in ({'PG_RO_HOST': 'writer.fixture'}, {'PG_RO_HOST': 'reader.fixture,writer.fixture'},
                           {'PG_RW_HOST': 'jdbc:postgresql://writer.fixture'}, {'PG_RO_HOST': 'reader.fixture:5432'},
                           {'PG_RO_HOST': 'user@reader.fixture'}, {'PG_RO_HOST': 'reader.fixture/path'},
                           {'PG_RO_HOST': 'reader..fixture'}, {'PG_RW_HOST': 'writer.-fixture'},
                           {'PG_DB': 'ticket_db?sslmode=disable'}, {'PG_USER': '   '}):
                reject(values, 'INVALID_TICKET_DB_ENDPOINT' if 'PG_USER' not in values else 'MISSING_SECRET_KEYS')
            for key in ('TICKET_DB_URL', 'TICKET_DB_USERNAME', 'TICKET_DB_PASSWORD', 'TICKET_LIST_REPLICA_ENABLED',
                        'TICKET_LIST_REPLICA_PASSWORD', 'TICKET_LIST_REPLICA_MAX_SAMPLE_AGE'):
                reject({key: 'retired'}, 'RETIRED_TICKET_DB_KEYS')
            for key in ('PG_WRITE_POOL_SIZE', 'PG_READ_POOL_SIZE'):
                database.pop(key)
            result = run({})
            assert result.returncode == 0, result.stdout + result.stderr
            stored = live('Secret-ticket-service-secret')['data']
            assert 'PG_WRITE_POOL_SIZE' not in stored and 'PG_READ_POOL_SIZE' not in stored
            database.update(PG_WRITE_POOL_SIZE='5', PG_READ_POOL_SIZE='2')
            mutations = [
                ('hpa', lambda doc: doc['spec'].update(minReplicas=2, maxReplicas=2), 'INVALID_TICKET_RECOVERY_PROFILE'),
                ('hpa', lambda doc: doc['spec'].update(maxReplicas=2), 'INVALID_TICKET_RECOVERY_PROFILE'),
                ('deployment', lambda doc: doc['spec'].update(strategy={'type': 'Recreate'}), 'CAPACITY_RENDER_REJECTED'),
                ('deployment', lambda doc: doc['spec']['strategy']['rollingUpdate'].update(maxUnavailable=1), 'CAPACITY_RENDER_REJECTED'),
                ('deployment', lambda doc: doc['spec']['template']['spec'].update(nodeName='fixed'), 'INVALID_TICKET_RECOVERY_PROFILE'),
                ('deployment', lambda doc: doc['spec']['template']['spec'].setdefault('affinity', {}).update(podAntiAffinity={'requiredDuringSchedulingIgnoredDuringExecution': [dict(namespaces=['other'])]}), 'CAPACITY_RENDER_REJECTED'),
                ('deployment', lambda doc: doc['spec']['template']['spec'].setdefault('affinity', {}).update(podAntiAffinity={'requiredDuringSchedulingIgnoredDuringExecution': [dict(matchLabelKeys=['pod-template-hash'])]}), 'CAPACITY_RENDER_REJECTED'),
                ('configmap', lambda doc: doc['data'].update(SPRING_APPLICATION_JSON='{"management":{"endpoint":{"health":{"group":{"readiness":{"include":["readinessState","reader"]}}}}}}'), 'INVALID_TICKET_RECOVERY_PROFILE'),
            ]
            for extra in ({'PG_RO_HOST': 'override.fixture'}, {'TICKET_DB_URL': 'jdbc:postgresql://legacy.fixture/ticket_db'},
                          {'SPRING_CONFIG_IMPORT': 'file:/fixture-only.yaml'}, {'SPRING_PROFILES_ACTIVE': 'override'},
                          {'SPRING_APPLICATION_JSON': '{"app":{"db":{"read":{"jdbc-url":"override"}}}}'},
                          {'spring.application.json': '{"spring.datasource.url":"override"}'},
                          {'SPRING_APPLICATION_JSON': '{"ticket":{"list-replica":{"enabled":false}}}'},
                          {'JAVA_TOOL_OPTIONS': '-Dapp.db.read.jdbc-url=override'}):
                mutations.append(('configmap', lambda doc, extra=extra: doc['data'].update(extra), 'INVALID_TICKET_DB_SOURCE'))
            for extra in ({'name': 'PG_RO_HOST', 'value': 'override.fixture'},
                          {'name': 'JAVA_TOOL_OPTIONS', 'value': '-Dspring.datasource.url=override'}):
                mutations.append(('deployment', lambda doc, extra=extra: doc['spec']['template']['spec']['containers'][0].setdefault('env', []).append(extra), 'INVALID_TICKET_DB_SOURCE'))
            mutations.append(('deployment', lambda doc: doc['spec']['template']['spec']['containers'][0].update(args=['--app.db.read.jdbc-url=override']), 'INVALID_TICKET_DB_SOURCE'))
            for name, change, marker in mutations:
                path = app / (name + '.yaml')
                original = path.read_bytes()
                doc = json.loads(original)
                change(doc)
                path.write_text(json.dumps(doc))
                try:
                    reject({}, marker)
                finally:
                    path.write_bytes(original)
            for path in (app / 'pdb.yaml', root / 'api/PodDisruptionBudget.json'):
                path.write_text('{"apiVersion":"policy/v1","kind":"PodDisruptionBudget","metadata":{"name":"ticket-service"}}')
                try:
                    reject({}, 'TICKET_UNMANAGED_PDB_PRESENT')
                finally:
                    path.unlink()
            (root / 'ticket-hpa-drift-after-rollout').touch()
            assert run({}).returncode == 0
            assert live('HorizontalPodAutoscaler')['spec']['maxReplicas'] == 1
            live_path = root / 'api/Deployment.json'
            doc = live('Deployment')
            doc['spec']['template']['spec'].setdefault('affinity', {})['nodeAffinity'] = {'requiredDuringSchedulingIgnoredDuringExecution': {'nodeSelectorTerms': []}}
            live_path.write_text(json.dumps(doc))
            assert run({}, 'recreate').returncode == 0
            assert not live('Deployment')['spec']['template']['spec']['affinity'].get('nodeAffinity')
            newest = (state / 'current').read_text().strip()
            assert not (state / newest / 'writer-baseline').exists()
            legacy = state / ('1700000000-' + SHA[:12] + '-778')
            shutil.copytree(state / newest, legacy)
            old_image = REPOSITORY.replace('payment-service', 'ticket-service') + 'e' * 64
            (legacy / 'image').write_text(old_image + '\n')
            doc = json.loads((legacy / 'deployment.json').read_text())
            doc['spec']['template']['metadata']['annotations']['flash-ticket/release'] = legacy.name
            doc['spec']['template']['spec']['containers'][0]['image'] = old_image
            (legacy / 'deployment.json').write_text(json.dumps(doc))
            old_config = json.loads((legacy / 'configmap.json').read_text())
            old_config['data'].update(TICKET_DB_URL='jdbc:postgresql://writer.fixture:5432/ticket_db', TICKET_DB_USERNAME='legacy_ticket')
            (legacy / 'configmap.json').write_text(json.dumps(old_config))
            old_secret = json.loads((legacy / 'secret-env.json').read_text())
            old_secret['data'] = {key: base64.b64encode(value.encode()).decode() for key, value in dict(business, TICKET_DB_PASSWORD='legacy-ticket-password', TICKET_LIST_REPLICA_ENABLED='false').items()}
            (legacy / 'secret-env.json').write_text(json.dumps(old_secret))
            preserved = {path.name: path.read_bytes() for path in legacy.iterdir() if path.is_file() and path.name in ('image', 'deployment.json', 'configmap.json', 'secret-env.json', 'secret-qr.json', 'hpa.json')}
            new_image = command[3]
            command[3] = old_image
            (state / 'previous').write_text(legacy.name + '\n')
            result = run({}, 'rollback')
            assert result.returncode == 0, result.stdout + result.stderr
            assert (state / 'current').read_text().strip() == legacy.name
            assert live('Secret-ticket-service-secret') == old_secret
            assert live('ConfigMap') == old_config
            assert live('Deployment')['spec']['template']['spec']['containers'][0]['image'] == old_image
            assert live('Secret-ticket-qr-key-ring')['data'] == original_qr
            command[3] = new_image
            (root / 'fail-once').touch()
            result = run({})
            assert result.returncode and 'RESTORED_PREVIOUS' in result.stderr, result.stdout + result.stderr
            assert (state / 'current').read_text().strip() == (state / 'previous').read_text().strip() == legacy.name
            assert live('Secret-ticket-service-secret') == old_secret and live('ConfigMap') == old_config
            assert live('Deployment')['spec']['template']['spec']['containers'][0]['image'] == old_image
            assert (root / 'state/k8s/ticket-service.current').read_text().strip() == old_image
            assert run({}).returncode == 0
            modern = (state / 'current').read_text().strip()
            assert (state / 'previous').read_text().strip() == legacy.name
            assert live('Secret-ticket-service-secret')['data']['PG_PASSWORD'] == base64.b64encode(database['PG_PASSWORD'].encode()).decode()
            assert 'TICKET_DB_URL' not in live('ConfigMap')['data']
            command[3] = old_image
            assert run({}, 'rollback').returncode == 0
            command[3] = new_image
            env_file.unlink()
            result = subprocess.run([*command, 'rollback'], env=env, capture_output=True, text=True, timeout=90)
            assert result.returncode == 0, result.stdout + result.stderr
            assert (state / 'current').read_text().strip() == modern
            assert live('Deployment')['spec']['template']['spec']['containers'][0]['image'] == command[3]
            assert 'PG_PASSWORD' in live('Secret-ticket-service-secret')['data']
            assert preserved == {name: (legacy / name).read_bytes() for name in preserved}, 'LEGACY_TICKET_SNAPSHOT_MUTATED'
            # Legacy HPA1/2 remains rollback-only, never an accepted new deployment profile.
            old_hpa = json.loads((legacy / 'hpa.json').read_text())
            old_hpa['spec']['maxReplicas'] = 2
            (legacy / 'hpa.json').write_text(json.dumps(old_hpa))
            doc = json.loads((legacy / 'deployment.json').read_text())
            doc['spec']['template']['spec']['affinity'] = {'nodeAffinity': {'requiredDuringSchedulingIgnoredDuringExecution': {'nodeSelectorTerms': []}}}
            (legacy / 'deployment.json').write_text(json.dumps(doc))
            (state / 'previous').write_text(legacy.name + '\n')
            command[3] = old_image
            result = subprocess.run([*command, 'rollback'], env=env, capture_output=True, text=True, timeout=90)
            assert result.returncode == 0, result.stdout + result.stderr
            assert live('HorizontalPodAutoscaler')['spec']['maxReplicas'] == 2
            assert 'nodeAffinity' in live('Deployment')['spec']['template']['spec']['affinity']
        finally:
            server.shutdown()
    print('Ticket fixtures passed: PG source/budget, recovery-1/no-PDB, old/new image-config rollback and failure restore.')

if __name__ == '__main__':
    if sys.argv[1:2] == ['--kubectl']:
        fake_kubectl()
    else:
        run_fixtures()
