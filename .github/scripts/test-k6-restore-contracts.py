"""Offline restore-only contracts; not evidence of data or cluster readiness."""
from pathlib import Path
import importlib.util
import re
import shutil
import subprocess
import tempfile
import unittest

import yaml

ROOT = Path(__file__).resolve().parents[2] / 'deploy/migration/k6-capacity'


class RestoreContracts(unittest.TestCase):
    def test_imported_volumes_private_ports_and_no_initializers(self):
        for name in ('postgres-primary', 'postgres-standby', 'redis', 'mongodb', 'rabbitmq'):
            with self.subTest(service=name):
                path = ROOT / (name + '.compose.yaml')
                self.assertTrue(path.is_file(), str(path))
                text = path.read_text(encoding='utf-8')
                document = yaml.safe_load(text)
                service = document['services'][name]
                self.assertIn(':?', service['image'])
                self.assertNotIn('post_start', service)
                self.assertNotIn('build', service)
                self.assertEqual(service['restart'], 'no')
                self.assertTrue(all(volume.get('external') is True for volume in document['volumes'].values()))
                self.assertTrue(all(':?' in volume['name'] for volume in document['volumes'].values()))
                for port in service['ports']:
                    self.assertIn(':?', port['host_ip'])
                    self.assertEqual(port['published'], str(port['target']))
                self.assertNotIn('docker-entrypoint-initdb.d', text)
                self.assertNotIn('POSTGRES_PASSWORD', text)
                self.assertNotIn('MONGO_INITDB', text)
                for mount in service.get('volumes', []):
                    if isinstance(mount, dict) and mount.get('type') == 'bind':
                        self.assertTrue(mount['read_only'])
                        self.assertFalse(mount['bind']['create_host_path'])

    def test_maintenance_exact_issuer_get_exception_and_existing_port(self):
        source = ROOT / 'render-maintenance.py'
        self.assertTrue(source.is_file())
        spec = importlib.util.spec_from_file_location('maintenance', source)
        module = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(module)
        inventory = {'frontendImage': 'ghcr.io/levanminh04/flash-ticket-platform/frontend@sha256:' + 'b' * 64,
                     'webHost': 'web.fixture.invalid', 'issuer': 'https://auth.fixture.invalid/realms/test-realm'}
        documents = list(yaml.safe_load_all(module.render(inventory)))
        deployment = next(item for item in documents if item['kind'] == 'Deployment')
        self.assertEqual(deployment['spec']['replicas'], 1)
        self.assertEqual(deployment['spec']['strategy']['type'], 'Recreate')
        container = deployment['spec']['template']['spec']['containers'][0]
        self.assertEqual(container['ports'][0]['containerPort'], 5173)
        self.assertEqual(container['image'], inventory['frontendImage'])
        route = next(item for item in documents if item['kind'] == 'IngressRoute')['spec']
        self.assertEqual(route['entryPoints'], ['websecure'])
        self.assertEqual(route['routes'][0]['match'], 'Host(`auth.fixture.invalid`) && Method(`GET`) && (Path(`/realms/test-realm/.well-known/openid-configuration`) || Path(`/realms/test-realm/protocol/openid-connect/certs`))')
        self.assertEqual(route['routes'][0]['priority'], 10001)
        self.assertEqual(route['routes'][1]['priority'], 10000)
        self.assertEqual(route['routes'][1].get('middlewares'), [{'name': 'capacity-maintenance-path'}])
        middleware = next(item for item in documents if item['kind'] == 'Middleware')
        self.assertEqual(middleware['spec']['replacePath']['path'], '/__capacity_maintenance')
        self.assertEqual(route['routes'][0]['services'][0]['port'], 8080)
        nginx = next(item for item in documents if item['kind'] == 'ConfigMap')['data']['nginx.conf']
        self.assertIn('return 503;', nginx)
        self.assertIn('Retry-After', nginx)
        for wrong in ('http://auth.fixture.invalid/realms/test', 'https://auth.fixture.invalid/realms/test?query=1', 'https://auth.fixture.invalid/realms/test/extra'):
            with self.assertRaises(ValueError):
                module.render({**inventory, 'issuer': wrong})
        with self.assertRaises(ValueError):
            module.render({**inventory, 'frontendImage': 'frontend:latest'})

    def test_compose_resolves_explicit_fixture_inventory(self):
        docker = shutil.which('docker')
        self.assertIsNotNone(docker, 'Docker Compose CLI required; daemon is not contacted')
        with tempfile.TemporaryDirectory() as directory:
            inventory = Path(directory) / 'fixture.env'
            for path in ROOT.glob('*.compose.yaml'):
                values = {}
                for key in re.findall(r'\$\{([A-Z0-9_]+):\?', path.read_text()):
                    if key.endswith('_IMAGE'):
                        values[key] = 'fixture.invalid/restore@sha256:' + 'a' * 64
                    elif key.endswith(('_UID', '_GID')):
                        values[key] = '1000'
                    elif key.endswith('_PRIVATE_IP'):
                        values[key] = '10.0.0.1'
                    elif key.endswith(('_VOLUME', '_NETWORK')):
                        values[key] = 'fixture-' + key.lower().replace('_', '-')
                    else:
                        values[key] = '/fixture/' + key.lower()
                inventory.write_text(''.join(key + '=' + value + '\n' for key, value in values.items()))
                result = subprocess.run([docker, 'compose', '--env-file', str(inventory), '-f', str(path), 'config', '--quiet'], capture_output=True, text=True, timeout=30)
                self.assertEqual(result.returncode, 0, path.name + ': ' + result.stderr)

    def test_postgres_budget_and_seed_guards(self):
        for name, memory, buffers, work in (('postgres-primary', '5g', '1GB', '4MB'), ('postgres-standby', '3g', '512MB', '2MB')):
            self.assertTrue((ROOT / (name + '.compose.yaml')).is_file(), name)
            service = yaml.safe_load((ROOT / (name + '.compose.yaml')).read_text())['services'][name]
            self.assertEqual(service['mem_limit'], memory)
            self.assertNotIn('cpus', service)
            command = service['command']
            for setting in ('max_connections=150', 'superuser_reserved_connections=3', 'shared_buffers=' + buffers, 'work_mem=' + work, 'fsync=on', 'full_page_writes=on'):
                self.assertIn(setting, command)
            entry = '\n'.join(service['entrypoint'])
            self.assertIn('PG_VERSION', entry)
            self.assertIn('standby.signal', entry)
            self.assertNotIn('docker-entrypoint.sh', entry)
            if name == 'postgres-primary':
                self.assertIn('synchronous_standby_names=ANY 1 (ft176_standby)', command)
                self.assertIn('synchronous_commit=on', command)

    def test_redis_and_rabbit_preserve_restored_identity(self):
        self.assertTrue((ROOT / 'redis.compose.yaml').is_file())
        redis = yaml.safe_load((ROOT / 'redis.compose.yaml').read_text())['services']['redis']
        self.assertEqual(redis['mem_limit'], '2g')
        entry = '\n'.join(redis['entrypoint'])
        self.assertIn('AOF_MANIFEST', entry)
        self.assertIn('--maxmemory 1gb --maxmemory-policy noeviction', entry)
        self.assertNotIn('--appendfsync', entry)
        rabbit = yaml.safe_load((ROOT / 'rabbitmq.compose.yaml').read_text())['services']['rabbitmq']
        self.assertEqual(rabbit['hostname'], 'rabbitmq')
        self.assertEqual(rabbit['environment']['RABBITMQ_NODENAME'], 'rabbit@rabbitmq')
        self.assertEqual(rabbit['mem_limit'], '2g')
        text = (ROOT / 'rabbitmq.compose.yaml').read_text()
        for forbidden in ('change_password', 'set_permissions', 'delete_user', 'RABBITMQ_DEFAULT', 'definitions.json'):
            self.assertNotIn(forbidden, text)
        mongo = yaml.safe_load((ROOT / 'mongodb.compose.yaml').read_text())['services']['mongodb']
        self.assertEqual(mongo['mem_limit'], '2g')
        self.assertIn('0.5', '\n'.join(mongo['entrypoint']))


if __name__ == '__main__':
    unittest.main()
