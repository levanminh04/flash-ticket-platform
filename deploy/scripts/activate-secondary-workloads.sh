#!/usr/bin/env bash
# Config-only operation, not a release deploy. Keep the existing CD lock throughout.
set -euo pipefail
umask 077
app_root=${4:-/opt/flash-ticket-app}
[[ -d $app_root/state/k8s ]] || { printf '%s\n' SECONDARY_ACTIVATION_STATE_REQUIRED >&2; exit 1; }
exec 9> "$app_root/state/k8s/deploy.lock"
flock -w 600 9
python3 - "${1:-}" "${2:-}" "${3:-}" "$app_root" "${BASH_SOURCE[0]}" <<'PY'
import base64
import copy
import hashlib
import ipaddress
import json
import os
from pathlib import Path
import re
import runpy
import subprocess
import sys
import tempfile
import time

POLICY = None
NODE_POLICY = None
DATASTORES = {'ft176', 'ft197', 'ft205', 'ft254'}
APPLICATIONS = {'ft0', 'ft12', 'ft126', 'ft183', 'ft243', 'ft7'}
ELIGIBLE = 'flash-ticket.io/secondary-eligible'
POOL = 'flash-ticket.io/secondary-pool'
CONFIG_KEYS = ('cgroupDriver', 'cgroupsPerQOS', 'cgroupRoot', 'enforceNodeAllocatable',
               'kubeReserved', 'systemReserved', 'kubeReservedCgroup', 'systemReservedCgroup',
               'evictionHard', 'evictionSoft')
SOURCES = ('deploy/scripts/k6-capacity-profile.py', 'deploy/scripts/datastore-pod-budget.py',
           'deploy/scripts/activate-secondary-workloads.sh', 'deploy/k8s/profiles/k6-full-flow/profile.json')


def encoded(document):
    return json.dumps(document, sort_keys=True, separators=(',', ':')).encode()


def template_digest(workload):
    return hashlib.sha256(encoded(workload['spec']['template'])).hexdigest()


def placement_fields(workload):
    pod = workload['spec']['template']['spec']
    return {key: copy.deepcopy(pod[key]) for key in ('nodeSelector', 'tolerations', 'affinity') if key in pod}


def workload_snapshot(workload):
    # Không lưu env/Secret/annotation payload; chỉ hash template và các field thuộc thao tác.
    return {'uid': workload['metadata']['uid'], 'beforeDigest': template_digest(workload),
            'placement': placement_fields(workload), 'replicas': workload['spec']['replicas'],
            'images': [container['image'] for container in workload['spec']['template']['spec']['containers']]}


def service_contract(service, profile):
    if service not in profile['secondaryWorkloads']['services']:
        raise ValueError('SECONDARY_SERVICE_REJECTED')
    target = profile['targets'][service]
    return POLICY['capacity_contract']({'name': profile['name'], 'version': profile['version'],
        'phase': 'final', 'service': service, 'replicas': target['replicas'],
        'minReplicas': target['replicas'], 'maxReplicas': target['replicas'],
        'writerMax': target['writerMax'], 'readerMax': target['readerMax'],
        'placementMode': 'secondary-preferred-v1'}, service)


def workload_patch(service, workload, profile):
    contract = service_contract(service, profile)
    if workload['metadata']['name'] != service:
        raise ValueError('SECONDARY_WORKLOAD_IDENTITY')
    pod = workload['spec']['template']['spec']
    POLICY['check_placement'](pod, contract, allow_previous=True)
    target = profile['targets'][service]
    if workload['spec']['replicas'] != target['replicas'] or len(pod['containers']) != 1:
        raise ValueError('SECONDARY_RESOURCE_DRIFT')
    expected = {'requests': {'cpu': target['cpuMilli'], 'memory': target['memoryRequestMi'] * 1024 ** 2},
                'limits': {'memory': target['memoryLimitMi'] * 1024 ** 2}}
    observed = {scope: {key: quantity(value, cpu=key == 'cpu') for key, value in values.items()}
                for scope, values in pod['containers'][0].get('resources', {}).items()}
    # API chuẩn hóa1024Mi thành1Gi; so lượng thực nhưng không ghi lại resource strings.
    if observed != expected:
        raise ValueError('SECONDARY_RESOURCE_DRIFT')
    affinity = copy.deepcopy(pod.get('affinity', {}))
    affinity['nodeAffinity'] = contract['placement']['nodeAffinity']
    fields = {'nodeSelector': contract['placement']['nodeSelector'],
              'tolerations': contract['placement']['tolerations'], 'affinity': affinity}
    return [{'op': 'test', 'path': '/metadata/uid', 'value': workload['metadata']['uid']},
            {'op': 'test', 'path': '/spec/template', 'value': workload['spec']['template']}] + [
                {'op': 'add', 'path': '/spec/template/spec/' + key, 'value': value} for key, value in fields.items()]


def workload_rollback_patch(workload, snapshot):
    if workload['metadata']['uid'] != snapshot['uid']:
        raise ValueError('SECONDARY_ROLLBACK_CONFLICT')
    if template_digest(workload) == snapshot['beforeDigest']:
        return []
    if template_digest(workload) != snapshot.get('afterDigest'):
        raise ValueError('SECONDARY_ROLLBACK_CONFLICT')
    patch = [{'op': 'test', 'path': '/metadata/uid', 'value': snapshot['uid']},
             {'op': 'test', 'path': '/spec/template', 'value': workload['spec']['template']}]
    current = placement_fields(workload)
    for key in ('nodeSelector', 'tolerations', 'affinity'):
        if key in snapshot['placement']:
            patch.append({'op': 'add', 'path': '/spec/template/spec/' + key, 'value': snapshot['placement'][key]})
        elif key in current:
            patch.append({'op': 'remove', 'path': '/spec/template/spec/' + key})
    return patch


def quantity(value, cpu=False):
    match = re.fullmatch(r'([0-9]+)(m|Ki|Mi|Gi)?', str(value))
    if not match:
        raise ValueError('SECONDARY_QUANTITY_UNSUPPORTED')
    number, suffix = int(match[1]), match[2]
    if cpu:
        if suffix not in (None, 'm'):
            raise ValueError('SECONDARY_QUANTITY_UNSUPPORTED')
        return number if suffix == 'm' else number * 1000
    if suffix == 'm':
        raise ValueError('SECONDARY_QUANTITY_UNSUPPORTED')
    return number * {None: 1, 'Ki': 1024, 'Mi': 1024 ** 2, 'Gi': 1024 ** 3}[suffix]


def bound_node(node, binding):
    metadata, spec, status = node['metadata'], node.get('spec', {}), node['status']
    labels = metadata.get('labels', {})
    if (metadata['name'] != binding['name'] or metadata['uid'] != binding['uid']
            or metadata.get('deletionTimestamp') or spec.get('unschedulable')
            or any(key in labels for key in ('node-role.kubernetes.io/control-plane', 'node-role.kubernetes.io/master'))
            or labels.get('flash-ticket/role') != binding['role']
            or binding['internalIP'] not in [item['address'] for item in status['addresses'] if item['type'] == 'InternalIP']
            or quantity(status['capacity']['cpu'], cpu=True) != binding['capacityCpuMilli']
            or quantity(status['capacity']['memory']) != binding['capacityMemoryBytes']):
        raise ValueError('SECONDARY_NODE_IDENTITY_DRIFT')
    conditions = {item['type']: item['status'] for item in status.get('conditions', [])}
    if conditions.get('Ready') != 'True' or any(conditions.get(key) != 'False' for key in ('MemoryPressure', 'DiskPressure', 'PIDPressure')):
        raise ValueError('SECONDARY_NODE_NOT_HEALTHY')
    if binding['name'] in DATASTORES:
        if binding['role'] == 'application' or POLICY['SECONDARY_TOLERATION'] not in [
                {**item, 'operator': 'Equal'} for item in spec.get('taints', [])]:
            raise ValueError('SECONDARY_DATASTORE_TAINT_DRIFT')
    elif binding['name'] not in APPLICATIONS or binding['role'] != 'application':
        raise ValueError('SECONDARY_NODE_SCOPE_REJECTED')


def labels_patch(node, values):
    labels = node['metadata'].get('labels', {})
    for key, value in values.items():
        if key in labels and labels[key] != value:
            raise ValueError('SECONDARY_LABEL_CONFLICT')
    return [{'op': 'test', 'path': '/metadata/uid', 'value': node['metadata']['uid']},
            {'op': 'test', 'path': '/spec', 'value': node.get('spec', {})},
            {'op': 'test', 'path': '/metadata/labels', 'value': labels}] + [
                {'op': 'add', 'path': '/metadata/labels/' + key.replace('/', '~1'), 'value': value}
                for key, value in values.items() if labels.get(key) != value]


def datastore_labels_patch(node, binding, report, config, profile):
    bound_node(node, binding)
    policy = {**profile, 'nodeBinding': binding}
    expected = NODE_POLICY['budget_config'](binding['capacityCpuMilli'], binding['capacityMemoryBytes'], policy)
    if (binding['name'] not in DATASTORES or report.get('hostVerified') is not True
            or report.get('node') != binding['name'] or config.get('systemReserved') != expected['systemReserved']
            or config.get('enforceNodeAllocatable') != ['pods']
            or {key: value for key, value in config.items() if key != 'systemReserved'} != {
                key: value for key, value in binding['kubeletConfig'].items() if key != 'systemReserved'}
            or quantity(node['status']['allocatable']['cpu'], cpu=True) != 500
            or quantity(node['status']['allocatable']['memory']) != 3221225472):
        raise ValueError('SECONDARY_API_BUDGET_NOT_VERIFIED')
    facts = report['facts']
    if (facts['cpuQuota'] == 'max' or int(facts['cpuQuota']) * 1000 != facts['cpuPeriod'] * 500
            or facts['memoryMax'] != '3221225472'):
        raise ValueError('SECONDARY_HOST_BUDGET_NOT_VERIFIED')
    return labels_patch(node, {**profile['secondaryWorkloads']['selector'], **profile['secondaryWorkloads']['preference']})


def labels_rollback_patch(node, before, owned, uid):
    if node['metadata']['uid'] != uid:
        raise ValueError('SECONDARY_ROLLBACK_CONFLICT')
    current = node['metadata']['labels']
    patch = [{'op': 'test', 'path': '/metadata/uid', 'value': uid}]
    for key, value in owned.items():
        if current.get(key) == before.get(key):
            continue
        if current.get(key) != value:
            raise ValueError('SECONDARY_ROLLBACK_CONFLICT')
        path = '/metadata/labels/' + key.replace('/', '~1')
        patch.append({'op': 'test', 'path': path, 'value': value})
        patch.append({'op': 'add', 'path': path, 'value': before[key]} if key in before else {'op': 'remove', 'path': path})
    return patch


def validate_inventory(inventory):
    try:
        if (type(inventory.get('version')) is not int or inventory['version'] != 1
                or not re.fullmatch(r'[A-Za-z0-9][A-Za-z0-9_-]{0,79}', inventory['operation'])
                or not inventory.get('clusterUID') or inventory.get('exclusiveWindow') is not True
                or len(inventory['nodes']) != 4 or {item['name'] for item in inventory['nodes']} != DATASTORES
                or len(inventory['applicationNodes']) != 6
                or {item['name'] for item in inventory['applicationNodes']} != APPLICATIONS
                or not inventory.get('backendEndpoints')):
            raise ValueError('SECONDARY_INVENTORY_REJECTED')
        for node in inventory['nodes']:
            ssh = node['ssh']
            ipaddress.ip_address(node['internalIP'])
            ipaddress.ip_address(ssh['address'])
            if (not node['uid'] or not re.fullmatch(r'[a-z_][a-z0-9_-]*', ssh['user'])
                    or not re.fullmatch(r'[a-zA-Z0-9_.-]+', ssh['hostKeyAlias'])
                    or not re.fullmatch(r'SHA256:[A-Za-z0-9+/]{43}=?', ssh['hostKeySHA256'])
                    or not Path(ssh['identityFile']).is_absolute() or not Path(ssh['knownHostsFile']).is_absolute()):
                raise ValueError('SECONDARY_SSH_BINDING_REQUIRED')
        for endpoint in inventory['backendEndpoints']:
            if (not re.fullmatch(r'[A-Za-z0-9][A-Za-z0-9.-]*', endpoint['host'])
                    or type(endpoint['port']) is not int or not 1 <= endpoint['port'] <= 65535):
                raise ValueError('SECONDARY_BACKEND_PROBE_REJECTED')
    except (KeyError, TypeError):
        raise ValueError('SECONDARY_INVENTORY_REJECTED') from None


def command(args, input_text=None):
    try:
        return subprocess.run(args, input=input_text, capture_output=True, encoding='utf-8',
                              check=True, timeout=900).stdout
    except (OSError, subprocess.SubprocessError):
        # Không log argv/patch/SSH stderr: có thể chứa nội dung template riêng tư.
        raise ValueError('SECONDARY_COMMAND_FAILED') from None


class Activation:
    def __init__(self, inventory, bundle, app_root, script):
        global POLICY, NODE_POLICY
        self.inventory, self.app_root = inventory, Path(app_root)
        validate_inventory(inventory)
        self.root = self.app_root / 'operations' / inventory['operation']
        self.path = self.root / 'checkpoint.json'
        self.state = self.app_root / 'state/k8s'
        self.sources = {name: (Path(bundle) / name).read_bytes() for name in SOURCES}
        if self.sources['deploy/scripts/activate-secondary-workloads.sh'] != Path(script).read_bytes():
            raise ValueError('SECONDARY_BUNDLE_SCRIPT_MISMATCH')
        self.hashes = {name: hashlib.sha256(value).hexdigest() for name, value in self.sources.items()}
        POLICY = runpy.run_path(str(Path(bundle) / 'deploy/scripts/k6-capacity-profile.py'))
        NODE_POLICY = runpy.run_path(str(Path(bundle) / 'deploy/scripts/datastore-pod-budget.py'))
        self.profile = POLICY['load_profile'](Path(bundle))
        if POLICY['selection'](self.state) != 'k6-full-flow' or (self.app_root / 'state/maintenance').exists():
            raise ValueError('SECONDARY_FINAL_PROFILE_REQUIRED')
        self.epoch = POLICY['datastore_epoch'](self.state)
        if any(item['host'] not in self.epoch['endpoints'].values() for item in inventory['backendEndpoints']):
            raise ValueError('SECONDARY_BACKEND_EPOCH_MISMATCH')
        if self.root.is_symlink() or (os.name == 'posix' and self.root.exists() and (self.root.stat().st_mode & 0o077)):
            raise ValueError('SECONDARY_OPERATION_PATH_REJECTED')
        if self.path.exists():
            self.saved = json.loads(self.path.read_text())
            if (self.saved['inventoryHash'] != hashlib.sha256(encoded(inventory)).hexdigest()
                    or self.saved['hashes'] != self.hashes or self.saved['epoch'] != self.epoch):
                raise ValueError('SECONDARY_OPERATION_CONFLICT')
            for relative, digest in self.hashes.items():
                frozen = self.root / 'bundle' / relative
                if frozen.is_symlink() or not frozen.is_file() or hashlib.sha256(frozen.read_bytes()).hexdigest() != digest:
                    raise ValueError('SECONDARY_FROZEN_BUNDLE_CONFLICT')
        else:
            self.saved = None

    def kubectl(self, *args):
        return command(['kubectl', *args])

    def get(self, kind, name=None, namespace=None, extra=()):
        args = (['-n', namespace] if namespace else []) + ['get', kind]
        return json.loads(self.kubectl(*(args + ([name] if name else []) + list(extra) + ['-o', 'json'])))

    def configz(self, name):
        raw = json.loads(self.kubectl('get', '--raw', '/api/v1/nodes/' + name + '/proxy/configz'))['kubeletconfig']
        return {key: raw.get(key) for key in CONFIG_KEYS}

    def save(self):
        self.root.mkdir(parents=True, exist_ok=True, mode=0o700)
        fd, temporary = tempfile.mkstemp(dir=self.root)
        try:
            with os.fdopen(fd, 'wb') as stream:
                stream.write(encoded(self.saved) + b'\n')
            os.replace(temporary, self.path)
        finally:
            Path(temporary).unlink(missing_ok=True)

    def assert_cluster(self):
        if self.get('namespace', 'kube-system')['metadata']['uid'] != self.inventory['clusterUID']:
            raise ValueError('SECONDARY_CLUSTER_IDENTITY_MISMATCH')

    def patch(self, kind, name, operations, namespace=None):
        if not operations:
            return
        # Full-template CAS chỉ nằm trong file0600 tạm; không xuất vào argv hoặc log.
        fd, filename = tempfile.mkstemp(dir=self.root, suffix='.patch.json')
        try:
            with os.fdopen(fd, 'wb') as stream:
                stream.write(encoded(operations))
            self.kubectl(*((['-n', namespace] if namespace else []) + ['patch', kind, name,
                '--type=json', '--patch-file', filename]))
        finally:
            Path(filename).unlink(missing_ok=True)

    def remote(self, name, action):
        transport = next(item['ssh'] for item in self.inventory['nodes'] if item['name'] == name)
        keys = command(['ssh-keygen', '-F', transport['hostKeyAlias'], '-f', transport['knownHostsFile']])
        fingerprints = command(['ssh-keygen', '-lf', '/dev/stdin', '-E', 'sha256'], keys)
        if transport['hostKeySHA256'] not in [line.split()[1] for line in fingerprints.splitlines() if len(line.split()) > 1]:
            raise ValueError('SECONDARY_SSH_HOST_KEY_MISMATCH')
        files = {key: base64.b64encode(value).decode() for key, value in self.sources.items()}
        files['binding.json'] = base64.b64encode(encoded(self.saved['bindings'][name])).decode()
        payload = {'operation': self.inventory['operation'], 'action': action, 'files': files,
                   'hashes': {key: hashlib.sha256(base64.b64decode(value)).hexdigest() for key, value in files.items()},
                   'backendEndpoints': [] if action == 'rollback' else self.inventory['backendEndpoints']}
        program = 'payload = ' + repr(payload) + '\n' + '''import base64,hashlib,json,os,pathlib,socket,subprocess,sys
os.umask(0o077)
root=pathlib.Path('/opt/flash-ticket-infra/operations')/payload['operation']
for parent in (root,*root.parents):
    if parent.is_symlink() or (parent.exists() and (parent.stat().st_uid != 0 or parent.stat().st_mode & 0o022)):
        raise SystemExit('SECONDARY_REMOTE_PATH_REJECTED')
root.mkdir(parents=True,exist_ok=True,mode=0o700)
for name,value in payload['files'].items():
    target=root/name
    content=base64.b64decode(value,validate=True)
    if hashlib.sha256(content).hexdigest()!=payload['hashes'][name]: raise SystemExit('SECONDARY_REMOTE_CHECKSUM')
    for parent in (target,*target.parents):
        if parent==root.parent: break
        if parent.is_symlink(): raise SystemExit('SECONDARY_REMOTE_PATH_REJECTED')
    target.parent.mkdir(parents=True,exist_ok=True,mode=0o700)
    if target.exists():
        if target.read_bytes()!=content: raise SystemExit('SECONDARY_REMOTE_BUNDLE_CONFLICT')
    else:
        with target.open('xb') as stream: stream.write(content)
for endpoint in payload['backendEndpoints']:
    with socket.create_connection((endpoint['host'],endpoint['port']),timeout=5): pass
snapshot='/opt/flash-ticket-infra/state/secondary-pod-budget/'+payload['operation']
args=[sys.executable,'-I',str(root/'deploy/scripts/datastore-pod-budget.py'),payload['action'],
      '--release',str(root),'--binding',str(root/'binding.json'),'--snapshot-dir',snapshot]
result=subprocess.run(args,capture_output=True,text=True,timeout=600)
if result.returncode: raise SystemExit('SECONDARY_REMOTE_HELPER_FAILED')
print(json.dumps(json.loads(result.stdout)))
'''
        args = ['ssh', '-F', '/dev/null', '-o', 'BatchMode=yes', '-o', 'ConnectTimeout=10',
                '-o', 'StrictHostKeyChecking=yes', '-o', 'IdentitiesOnly=yes',
                '-o', 'UserKnownHostsFile=' + transport['knownHostsFile'],
                '-o', 'HostKeyAlias=' + transport['hostKeyAlias'], '-i', transport['identityFile'],
                transport['user'] + '@' + transport['address'], 'sudo python3 -I -']
        return json.loads(command(args, program))

    def pointers(self):
        return {str(path.relative_to(self.state)): path.read_text() for path in self.state.glob('*/current') if path.is_file()}

    def system_pods(self):
        result = {}
        for pod in self.get('pods', extra=('-A',))['items']:
            if pod['spec'].get('nodeName') not in DATASTORES or pod['metadata']['namespace'] == 'flash-ticket':
                continue
            statuses = pod.get('status', {}).get('containerStatuses', [])
            if pod['status'].get('phase') != 'Running' or not statuses or not all(item.get('ready') for item in statuses):
                raise ValueError('SECONDARY_SYSTEM_POD_NOT_READY')
            result[pod['metadata']['uid']] = {item['name']: item.get('restartCount', 0) for item in statuses}
        return result

    def oom_events(self):
        return sorted([item['metadata']['uid'], item['metadata']['resourceVersion']]
            for item in self.get('events', extra=('-A',))['items']
            if item.get('reason') in ('OOMKilling', 'SystemOOM', 'Evicted')
            and (item.get('involvedObject', {}).get('name') in DATASTORES
                 or item.get('involvedObject', {}).get('namespace') == 'flash-ticket'))

    def booking_check(self):
        hpa = self.get('hpa', 'booking-service', 'flash-ticket')['spec']
        if (hpa.get('minReplicas') != 2 or hpa.get('maxReplicas') != 7
                or hpa.get('metrics') != [{'type': 'Resource', 'resource': {'name': 'cpu',
                    'target': {'type': 'Utilization', 'averageUtilization': 60}}}]
                or hpa.get('behavior', {}).get('scaleUp', {}).get('stabilizationWindowSeconds') != 0
                or hpa.get('behavior', {}).get('scaleUp', {}).get('selectPolicy') not in (None, 'Max')
                or hpa.get('behavior', {}).get('scaleUp', {}).get('policies') != [
                    {'type': 'Pods', 'value': 2, 'periodSeconds': 30}]):
            raise ValueError('SECONDARY_BOOKING_DRIFT')
        pods = [pod for pod in self.get('pods', namespace='flash-ticket', extra=('-l',
            'app.kubernetes.io/name=booking-service'))['items'] if not pod['metadata'].get('deletionTimestamp')]
        if not 2 <= len(pods) <= 7:
            raise ValueError('SECONDARY_BOOKING_DRIFT')
        for pod in pods:
            result = self.kubectl('-n', 'flash-ticket', 'exec', pod['metadata']['name'], '--',
                                  'printenv', 'PG_WRITE_POOL_SIZE', 'PG_READ_POOL_SIZE')
            if result.splitlines() != ['6', '2']:
                raise ValueError('SECONDARY_BOOKING_POOL_DRIFT')

    def hpa_snapshot(self):
        relevant = set(self.profile['secondaryWorkloads']['services']) | {'booking-service'}
        result = {}
        for hpa in self.get('hpa', namespace='flash-ticket')['items']:
            spec = hpa['spec']
            service = spec.get('scaleTargetRef', {}).get('name')
            if service not in relevant:
                continue
            if service in result or spec['scaleTargetRef'].get('kind') != 'Deployment':
                raise ValueError('SECONDARY_HPA_DRIFT')
            if service != 'booking-service':
                count = self.profile['targets'][service]['replicas']
                if (spec.get('minReplicas'), spec.get('maxReplicas')) != (count, count):
                    raise ValueError('SECONDARY_HPA_DRIFT')
            result[service] = {'uid': hpa['metadata']['uid'], 'spec': spec}
        if not {'booking-service', 'event-service', 'user-service'}.issubset(result):
            raise ValueError('SECONDARY_HPA_DRIFT')
        return result

    def preflight(self):
        self.assert_cluster()
        self.booking_check()
        hpas = self.hpa_snapshot()
        if self.saved and hpas != self.saved['hpas']:
            raise ValueError('SECONDARY_HPA_DRIFT')
        if self.saved is None:
            bindings, nodes, workloads = {}, {}, {}
            for entry in self.inventory['nodes'] + self.inventory['applicationNodes']:
                name = entry['name']
                node = self.get('node', name)
                status = node['status']
                addresses = [item['address'] for item in status['addresses'] if item['type'] == 'InternalIP']
                binding = {'name': name, 'uid': entry['uid'], 'role': node['metadata']['labels'].get('flash-ticket/role'),
                    'internalIP': entry.get('internalIP', addresses[0]),
                    'capacityCpuMilli': quantity(status['capacity']['cpu'], cpu=True),
                    'capacityMemoryBytes': quantity(status['capacity']['memory'])}
                bound_node(node, binding)
                if ELIGIBLE in node['metadata']['labels'] or POOL in node['metadata']['labels']:
                    raise ValueError('SECONDARY_LABEL_ALREADY_OWNED')
                if name in DATASTORES:
                    binding['kubeletConfig'] = self.configz(name)
                    if binding['kubeletConfig'].get('systemReserved'):
                        raise ValueError('SECONDARY_RESERVATION_ALREADY_OWNED')
                bindings[name] = binding
                nodes[name] = {'labels': node['metadata']['labels'], 'allocatable': status['allocatable'],
                               'spec': node.get('spec', {})}
            for service in self.profile['secondaryWorkloads']['services']:
                workload = self.get('deployment', service, 'flash-ticket')
                workload_patch(service, workload, self.profile)
                workloads[service] = workload_snapshot(workload)
            self.saved = {'format': 1, 'phase': 'prepared', 'epoch': self.epoch,
                'inventoryHash': hashlib.sha256(encoded(self.inventory)).hexdigest(), 'hashes': self.hashes,
                'bindings': bindings, 'nodes': nodes, 'workloads': workloads, 'hpas': hpas, 'pointers': self.pointers(),
                'systemPods': self.system_pods(), 'oomEvents': self.oom_events(),
                'hostBefore': {}, 'nodeAttempts': [], 'labelIntents': [], 'workloadAttempts': []}
            self.save()
            for relative, content in self.sources.items():
                target = self.root / 'bundle' / relative
                target.parent.mkdir(parents=True, exist_ok=True, mode=0o700)
                with target.open('xb') as stream:
                    stream.write(content)
        elif self.saved['phase'] not in ('prepared', 'preflight'):
            raise ValueError('SECONDARY_OPERATION_REQUIRES_ROLLBACK_OR_NEW_ID')
        for service, snapshot in self.saved['workloads'].items():
            live = self.get('deployment', service, 'flash-ticket')
            if (live['metadata']['uid'] != snapshot['uid'] or template_digest(live) != snapshot['beforeDigest']
                    or live['spec']['replicas'] != snapshot['replicas']):
                raise ValueError('SECONDARY_WORKLOAD_DRIFT')
        # Toàn bộ transport/health đạt trước mutation quota hoặc label đầu tiên.
        for name in sorted(DATASTORES):
            binding = self.saved['bindings'][name]
            bound_node(self.get('node', name), binding)
            if self.configz(name) != binding['kubeletConfig']:
                raise ValueError('SECONDARY_KUBELET_CONFIG_DRIFT')
            facts = self.remote(name, 'inspect')
            NODE_POLICY['_check_host']({**self.profile, 'nodeBinding': binding}, facts)
            self.saved['hostBefore'][name] = facts
        self.saved['phase'] = 'preflight'
        self.save()

    def node_check(self, name):
        self.assert_cluster()
        binding = self.saved['bindings'][name]
        report = self.remote(name, 'verify')
        if not NODE_POLICY['_same_datastores'](self.saved['hostBefore'][name]['datastores'], report['facts']['datastores']):
            raise ValueError('SECONDARY_DATASTORE_RESTARTED')
        node = self.get('node', name)
        return node, datastore_labels_patch(node, binding, report, self.configz(name), self.profile)

    def wait_node_budget(self, name):
        # Node status/configz có thể đến sau cgroup; chỉ đọc lại, không restart lại.
        for attempt in range(60):
            try:
                return self.node_check(name)
            except ValueError as error:
                if str(error) != 'SECONDARY_API_BUDGET_NOT_VERIFIED' or attempt == 59:
                    raise
                time.sleep(2)

    def label_node(self, name, node, patch, values):
        self.saved['labelIntents'].append({'name': name, 'values': values})
        self.save()
        self.patch('node', name, patch)

    def rollout_check(self, service):
        self.kubectl('-n', 'flash-ticket', 'rollout', 'status', 'deployment/' + service, '--timeout=600s')
        live = self.get('deployment', service, 'flash-ticket')
        if live['metadata']['uid'] != self.saved['workloads'][service]['uid']:
            raise ValueError('SECONDARY_WORKLOAD_IDENTITY')
        pods = [pod for pod in self.get('pods', namespace='flash-ticket', extra=('-l',
            'app.kubernetes.io/name=' + service))['items'] if not pod['metadata'].get('deletionTimestamp')]
        if len(pods) != live['spec']['replicas'] or not pods:
            raise ValueError('SECONDARY_ROLLOUT_NOT_READY')
        for pod in pods:
            statuses = pod.get('status', {}).get('containerStatuses', [])
            if (pod['status'].get('phase') != 'Running' or pod['spec'].get('nodeName') not in DATASTORES | APPLICATIONS
                    or not statuses or not all(item.get('ready') for item in statuses)
                    or any(item.get('lastState', {}).get('terminated', {}).get('reason') == 'OOMKilled' for item in statuses)):
                raise ValueError('SECONDARY_ROLLOUT_NOT_READY')
        slices = self.get('endpointslices', namespace='flash-ticket', extra=('-l', 'kubernetes.io/service-name=' + service))
        ready = {endpoint['targetRef']['uid'] for item in slices['items'] for endpoint in item.get('endpoints', [])
                 if endpoint.get('conditions', {}).get('ready') is True and not endpoint.get('conditions', {}).get('terminating')
                 and endpoint.get('targetRef', {}).get('kind') == 'Pod'}
        if not {pod['metadata']['uid'] for pod in pods}.issubset(ready):
            raise ValueError('SECONDARY_ENDPOINTS_NOT_READY')
        # Dùng resolver có sẵn, không cài tool hoặc tạo Pod test mới.
        self.kubectl('-n', 'flash-ticket', 'exec', pods[0]['metadata']['name'], '--',
                     'getent', 'hosts', 'discovery-server.flash-ticket.svc.cluster.local')
        return live

    def final_check(self):
        self.booking_check()
        if self.hpa_snapshot() != self.saved['hpas']:
            raise ValueError('SECONDARY_HPA_DRIFT')
        for service, snapshot in self.saved['workloads'].items():
            live = self.rollout_check(service)
            if template_digest(live) != snapshot['afterDigest']:
                raise ValueError('SECONDARY_WORKLOAD_DRIFT')
            POLICY['check_placement'](live['spec']['template']['spec'], service_contract(service, self.profile))
        current = self.system_pods()
        if any(current.get(uid) != counts for uid, counts in self.saved['systemPods'].items()):
            raise ValueError('SECONDARY_SYSTEM_POD_CHANGED')
        if self.oom_events() != self.saved['oomEvents'] or self.pointers() != self.saved['pointers']:
            raise ValueError('SECONDARY_EVENTS_OR_POINTER_DRIFT')
        for name in sorted(DATASTORES):
            self.node_check(name)
        for name, binding in self.saved['bindings'].items():
            node = self.get('node', name)
            bound_node(node, binding)
            if node.get('spec', {}) != self.saved['nodes'][name]['spec']:
                raise ValueError('SECONDARY_NODE_SPEC_DRIFT')
            expected = {ELIGIBLE: 'true', **({POOL: 'limited'} if name in DATASTORES else {})}
            if any(node['metadata']['labels'].get(key) != value for key, value in expected.items()):
                raise ValueError('SECONDARY_LABEL_DRIFT')

    def apply(self):
        if self.saved and self.saved['phase'] == 'active':
            self.final_check()
            return
        self.preflight()
        try:
            self.saved['phase'] = 'applying'
            self.save()
            for name in sorted(DATASTORES):
                self.saved['nodeAttempts'].append(name)
                self.save()
                self.remote(name, 'apply')
                self.kubectl('wait', '--for=condition=Ready', 'node/' + name, '--timeout=120s')
                # Ba lần đọc qua một phút; runtime ghi đè quota sẽ chặn eligibility.
                for attempt in range(3):
                    node, patch = self.wait_node_budget(name)
                    if attempt != 2:
                        time.sleep(30)
                self.label_node(name, node, patch, {ELIGIBLE: 'true', POOL: 'limited'})
            for name in sorted(APPLICATIONS):
                node = self.get('node', name)
                bound_node(node, self.saved['bindings'][name])
                self.label_node(name, node, labels_patch(node, {ELIGIBLE: 'true'}), {ELIGIBLE: 'true'})
            for service, snapshot in self.saved['workloads'].items():
                live = self.get('deployment', service, 'flash-ticket')
                if (live['metadata']['uid'] != snapshot['uid'] or template_digest(live) != snapshot['beforeDigest']
                    or live['spec']['replicas'] != snapshot['replicas']):
                    raise ValueError('SECONDARY_WORKLOAD_DRIFT')
                patch = workload_patch(service, live, self.profile)
                predicted = copy.deepcopy(live)
                for entry in patch[2:]:
                    predicted['spec']['template']['spec'][entry['path'].rsplit('/', 1)[1]] = entry['value']
                snapshot['afterDigest'] = template_digest(predicted)
                self.saved['workloadAttempts'].append(service)
                self.save()
                self.patch('deployment', service, patch, 'flash-ticket')
                self.rollout_check(service)
            self.final_check()
            self.saved['phase'] = 'active'
            self.save()
        except (OSError, ValueError, KeyError, TypeError):
            self.saved['phase'] = 'failed'
            self.save()
            try:
                self.rollback()
            except (OSError, ValueError, KeyError, TypeError):
                self.saved['phase'] = 'rollback-needs-input'
                self.save()
                raise ValueError('SECONDARY_ROLLBACK_NEEDS_INPUT') from None
            raise ValueError('SECONDARY_APPLY_FAILED_ROLLED_BACK') from None

    def rollback(self):
        if not self.saved:
            raise ValueError('SECONDARY_SNAPSHOT_REQUIRED')
        self.assert_cluster()
        # Bỏ datastore eligibility trước; giữ fallback app cho tới khi workload restore xong.
        for entry in reversed(self.saved['labelIntents']):
            if entry['name'] in DATASTORES:
                self.restore_labels(entry)
        for service in reversed(self.saved['workloadAttempts']):
            live = self.get('deployment', service, 'flash-ticket')
            self.patch('deployment', service, workload_rollback_patch(live, self.saved['workloads'][service]), 'flash-ticket')
            restored = self.rollout_check(service)
            if template_digest(restored) != self.saved['workloads'][service]['beforeDigest']:
                raise ValueError('SECONDARY_ROLLBACK_CONFLICT')
        for entry in reversed(self.saved['labelIntents']):
            if entry['name'] in APPLICATIONS:
                self.restore_labels(entry)
        for name in reversed(self.saved['nodeAttempts']):
            self.remote(name, 'rollback')
            self.kubectl('wait', '--for=condition=Ready', 'node/' + name, '--timeout=120s')
            restored = False
            for attempt in range(60):
                node = self.get('node', name)
                bound_node(node, self.saved['bindings'][name])
                if (node['status']['allocatable'] == self.saved['nodes'][name]['allocatable']
                        and self.configz(name) == self.saved['bindings'][name]['kubeletConfig']):
                    restored = True
                    break
                if attempt != 59:
                    time.sleep(2)
            facts = self.remote(name, 'inspect')
            before = self.saved['hostBefore'][name]
            if (not restored or any(facts[key] != before[key] for key in ('cpuQuota', 'cpuPeriod', 'memoryMax'))
                    or not NODE_POLICY['_same_datastores'](before['datastores'], facts['datastores'])):
                raise ValueError('SECONDARY_NODE_ROLLBACK_NOT_VERIFIED')
        if self.pointers() != self.saved['pointers'] or any(
                self.system_pods().get(uid) != counts for uid, counts in self.saved['systemPods'].items()):
            raise ValueError('SECONDARY_ROLLBACK_NOT_VERIFIED')
        self.booking_check()
        self.saved['phase'] = 'rolled-back'
        self.save()

    def restore_labels(self, entry):
        name = entry['name']
        self.patch('node', name, labels_rollback_patch(self.get('node', name), self.saved['nodes'][name]['labels'],
                   entry['values'], self.saved['bindings'][name]['uid']))


def main():
    try:
        action, inventory_path, bundle, app_root, script = sys.argv[1:]
        if sys.platform != 'linux' or action not in ('preflight', 'apply', 'rollback'):
            raise ValueError('SECONDARY_COMMAND_REJECTED')
        path = Path(inventory_path)
        if path.is_symlink() or path.stat().st_uid != os.geteuid() or path.stat().st_mode & 0o077:
            raise ValueError('SECONDARY_PROTECTED_INVENTORY_REQUIRED')
        operation = Activation(json.loads(path.read_text()), bundle, app_root, script)
        if action == 'preflight':
            operation.preflight()
        elif action == 'apply':
            operation.apply()
        else:
            operation.rollback()
        print(json.dumps({'operation': operation.inventory['operation'], 'phase': operation.saved['phase']}))
        return 0
    except (OSError, ValueError, KeyError, TypeError, IndexError):
        print('SECONDARY_ACTIVATION_REJECTED', file=sys.stderr)
        return 1


if __name__ == '__main__':
    raise SystemExit(main())
PY
