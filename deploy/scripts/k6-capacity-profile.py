"""Bounded capacity renderer, called under deploy-k8s-service.sh's global flock.

Only local revision files are read/written; no network or credential output.
"""
import base64
import copy
import json
from pathlib import Path
import re
import sys
import hashlib
import os
import stat
from decimal import Decimal

# Approval envelope, not an unrestricted profile language.
LIMITS = {
    'api-gateway': (4, 350, 512, 1024, 0, 0),
    'event-service': (4, 350, 512, 1024, 2, 4),
    'booking-service': (2, 600, 768, 1536, 6, 2),
    'payment-service': (3, 400, 640, 1024, 8, 2),
    'ticket-service': (3, 400, 512, 1024, 6, 2),
    'user-service': (1, 100, 384, 768, 0, 0),
    'keycloak': (1, 250, 512, 1024, 20, 0),
    'discovery-server': (1, 50, 256, 384, 0, 0),
    'frontend': (1, 25, 32, 64, 0, 0),
    'assistant-service': (1, 200, 512, 768, 0, 0),
}
FIELDS = ('replicas', 'cpuMilli', 'memoryRequestMi', 'memoryLimitMi', 'writerMax', 'readerMax')
ROLE = {'flash-ticket/role': 'application'}
SECONDARY_POLICY = {
    'services': ['assistant-service', 'user-service', 'event-service'],
    'budget': {'cpuMilli': 500, 'memoryMi': 3072},
    'selector': {'flash-ticket.io/secondary-eligible': 'true'},
    'preference': {'flash-ticket.io/secondary-pool': 'limited'},
}
SECONDARY_TOLERATION = {'key': 'flash-ticket.io/dedicated', 'operator': 'Equal',
                        'value': 'datastore', 'effect': 'NoSchedule'}
SECONDARY_AFFINITY = {'preferredDuringSchedulingIgnoredDuringExecution': [{
    'weight': 100, 'preference': {'matchExpressions': [{
        'key': 'flash-ticket.io/secondary-pool', 'operator': 'In', 'values': ['limited']}]}}]}


def load_json(path):
    return json.loads(path.read_text(encoding='utf-8'))


def save_json(path, document):
    path.write_text(json.dumps(document, indent=2) + '\n', encoding='utf-8')


def load_profile(release):
    profile = load_json(release / 'deploy/k8s/profiles/k6-full-flow/profile.json')
    if (profile.get('name') != 'k6-full-flow' or type(profile.get('version')) is not int
            or profile['version'] != 2 or set(profile.get('targets', {})) != set(LIMITS)):
        raise ValueError('CAPACITY_PROFILE_INVALID')
    # Không cho mở thêm service hoặc tăng ngân sách node qua JSON tùy ý.
    if profile.get('secondaryWorkloads') != SECONDARY_POLICY:
        raise ValueError('CAPACITY_PROFILE_SECONDARY_POLICY')
    budget = profile['secondaryWorkloads']['budget']
    if any(type(budget[key]) is not int for key in ('cpuMilli', 'memoryMi')):
        raise ValueError('CAPACITY_PROFILE_SECONDARY_POLICY')
    for service, bounds in LIMITS.items():
        target = profile['targets'][service]
        if tuple(target.get(key, 0) for key in FIELDS) != bounds or any(type(target.get(key, 0)) is not int for key in FIELDS):
            raise ValueError('CAPACITY_PROFILE_BUDGET')
        for key, expected in (('minReplicas', bounds[0]), ('maxReplicas', 7 if service == 'booking-service' else bounds[0])):
            value = target.get(key, expected)
            if type(value) is not int or value != expected:
                raise ValueError('CAPACITY_PROFILE_BUDGET')
    return profile


def capacity_contract(metadata: dict, service: str) -> dict:
    """Policy dùng chung cho render/admission/post-check, kể cả snapshot v1."""
    if metadata.get('name') != 'k6-full-flow':
        if metadata.get('name') not in (None, 'baseline'):
            raise ValueError('CAPACITY_CONTRACT_INVALID')
        return {'active': False}
    version = metadata.get('version')
    if (type(version) is not int or version not in (1, 2) or service not in LIMITS
            or metadata.get('service') != service or metadata.get('phase') not in ('final', 'bootstrap')):
        raise ValueError('CAPACITY_CONTRACT_INVALID')
    count, _, _, _, writer, reader = LIMITS[service]
    # Rollback v1 giữ đúng fixed4 và pool10/4; không nâng policy snapshot cũ.
    if version == 1 and service == 'booking-service':
        count, writer, reader = 4, 10, 4
    minimum = 1 if metadata['phase'] == 'bootstrap' else count
    maximum = 7 if version == 2 and service == 'booking-service' and metadata['phase'] == 'final' else minimum
    secondary = version == 2 and service in SECONDARY_POLICY['services']
    mode = 'secondary-preferred-v1' if secondary else 'application-v1'
    expected = {'replicas': minimum, 'writerMax': writer, 'readerMax': reader}
    if version == 2:
        expected.update(minReplicas=minimum, maxReplicas=maximum, placementMode=mode)
    for key, value in expected.items():
        actual = metadata.get(key)
        if actual != value or type(actual) is not type(value):
            raise ValueError('CAPACITY_CONTRACT_INVALID')
    if version == 1 and any(key in metadata and metadata[key] != value for key, value in (
            ('minReplicas', minimum), ('maxReplicas', maximum), ('placementMode', mode))):
        raise ValueError('CAPACITY_CONTRACT_INVALID')
    placement = {'nodeSelector': dict(SECONDARY_POLICY['selector'] if secondary else ROLE),
                 'tolerations': [dict(SECONDARY_TOLERATION)] if secondary else [],
                 'nodeAffinity': copy.deepcopy(SECONDARY_AFFINITY) if secondary else None}
    return {'active': True, 'service': service, 'minReplicas': minimum, 'maxReplicas': maximum,
            'writerMax': writer, 'readerMax': reader, 'placement': placement}


def check_placement(pod: dict, contract: dict, allow_previous: bool = False) -> None:
    """Chỉ nhận policy đã duyệt; chuyển tiếp không có nghĩa bỏ qua pinning."""
    expected = contract['placement']
    actual = {'nodeSelector': pod.get('nodeSelector') or {},
              'tolerations': pod.get('tolerations') or [],
              'nodeAffinity': pod.get('affinity', {}).get('nodeAffinity')}
    allowed = [expected]
    if allow_previous:
        previous = {'nodeSelector': dict(ROLE), 'tolerations': [], 'nodeAffinity': None}
        allowed.extend((previous, {**previous, 'nodeSelector': {}}))
        # Rollback Event v1 từ v2 phải nhận đúng placement v2 đã biết, không nhận pinning tùy ý.
        if contract.get('service') in SECONDARY_POLICY['services']:
            allowed.append({'nodeSelector': dict(SECONDARY_POLICY['selector']),
                            'tolerations': [dict(SECONDARY_TOLERATION)],
                            'nodeAffinity': copy.deepcopy(SECONDARY_AFFINITY)})
    if pod.get('nodeName'):
        raise ValueError('CAPACITY_NODE_PINNING_PRESENT')
    if actual not in allowed:
        if actual['tolerations'] not in [item['tolerations'] for item in allowed]:
            raise ValueError('CAPACITY_NODE_PLACEMENT_REJECTED')
        raise ValueError('CAPACITY_NODE_PINNING_PRESENT')


def selection(state):
    path = state / 'capacity-profile.env'
    if not path.exists():
        return 'baseline'
    lines = [line.strip() for line in path.read_text(encoding='utf-8-sig').splitlines()
             if line.strip() and not line.lstrip().startswith('#')]
    if len(lines) != 1 or not re.fullmatch(r'K8S_CAPACITY_PROFILE=(baseline|k6-full-flow)', lines[0]):
        raise ValueError('CAPACITY_PROFILE_SELECTION')
    return lines[0].split('=', 1)[1]


def datastore_epoch(state):
    path = state / 'datastore-epoch.json'
    if not path.exists():
        return {'epoch': 'legacy-ft84', 'endpoints': {}}
    epoch = load_json(path)
    if not re.fullmatch(r'[A-Za-z0-9][A-Za-z0-9_.-]{0,95}', epoch.get('epoch', '')) or not isinstance(epoch.get('endpoints'), dict):
        raise ValueError('DATASTORE_EPOCH_INVALID')
    return epoch


def check_revision_epoch(root, state):
    current = datastore_epoch(state)['epoch']
    path = root / 'capacity-profile.json'
    saved = load_json(path).get('datastoreEpoch') if path.exists() else 'legacy-ft84'
    if saved != current:
        raise ValueError('DATASTORE_EPOCH_MISMATCH')


DATASTORES = {'ft176', 'ft197', 'ft205', 'ft254'}
APPLICATIONS = {'ft0', 'ft12', 'ft126', 'ft183', 'ft243', 'ft7'}
PROFILE_PATH = 'deploy/k8s/profiles/k6-full-flow/profile.json'
SECONDARY_ERRORS = {
    'SECONDARY_ACTIVATION_REQUIRED', 'SECONDARY_ACTIVATION_AMBIGUOUS',
    'SECONDARY_CHECKPOINT_INVALID', 'SECONDARY_CHECKPOINT_PATH_REJECTED',
    'SECONDARY_PROFILE_MISMATCH', 'SECONDARY_CLUSTER_IDENTITY_MISMATCH',
    'SECONDARY_EPOCH_MISMATCH', 'SECONDARY_NODE_IDENTITY_DRIFT',
    'SECONDARY_NODE_NOT_HEALTHY', 'SECONDARY_DATASTORE_TAINT_DRIFT',
    'SECONDARY_NODE_SCOPE_REJECTED', 'SECONDARY_NODE_TAINT_DRIFT', 'SECONDARY_LABEL_DRIFT',
    'SECONDARY_API_BUDGET_NOT_VERIFIED', 'SECONDARY_QUANTITY_UNSUPPORTED',
}


def quantity(value, cpu=False):
    match = re.fullmatch(r'([0-9]+(?:\.[0-9]+)?)(m|Ki|Mi|Gi)?', str(value))
    if not match or (cpu and match[2] not in (None, 'm')) or (not cpu and match[2] == 'm'):
        raise ValueError('SECONDARY_QUANTITY_UNSUPPORTED')
    number, suffix = Decimal(match[1]), match[2]
    multiplier = (1 if suffix == 'm' else 1000) if cpu else {None: 1, 'Ki': 1024, 'Mi': 1024 ** 2, 'Gi': 1024 ** 3}[suffix]
    result = number * multiplier
    if result != int(result):
        raise ValueError('SECONDARY_QUANTITY_UNSUPPORTED')
    return int(result)


def bound_node(node, binding):
    """Cùng identity/health contract cho activation và admission CD sau khi chờ lock."""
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
        if binding['role'] == 'application' or SECONDARY_TOLERATION not in [
                {**item, 'operator': 'Equal'} for item in spec.get('taints', [])]:
            raise ValueError('SECONDARY_DATASTORE_TAINT_DRIFT')
    elif binding['name'] not in APPLICATIONS or binding['role'] != 'application':
        raise ValueError('SECONDARY_NODE_SCOPE_REJECTED')


def secondary_required(metadata, service):
    contract = capacity_contract(metadata, service)
    return contract['active'] and metadata['version'] == 2 and service in SECONDARY_POLICY['services']


def check_secondary_admission(metadata, checkpoint, nodes, cluster_uid, epoch, profile_hash):
    """Thuần dữ liệu: checkpoint active là bằng chứng activation cũ, API là quan sát mới."""
    if not secondary_required(metadata, metadata.get('service')):
        return
    if checkpoint.get('phase') != 'active':
        raise ValueError('SECONDARY_ACTIVATION_REQUIRED')
    if (type(checkpoint.get('format')) is not int or checkpoint['format'] != 1
            or not isinstance(checkpoint.get('bindings'), dict)
            or set(checkpoint['bindings']) != DATASTORES | APPLICATIONS
            or any(not isinstance(binding, dict) for binding in checkpoint['bindings'].values())):
        raise ValueError('SECONDARY_CHECKPOINT_INVALID')
    if not cluster_uid or checkpoint.get('clusterUID') != cluster_uid:
        raise ValueError('SECONDARY_CLUSTER_IDENTITY_MISMATCH')
    if checkpoint.get('epoch') != epoch or metadata.get('datastoreEpoch') != epoch['epoch']:
        raise ValueError('SECONDARY_EPOCH_MISMATCH')
    if checkpoint.get('hashes', {}).get(PROFILE_PATH) != profile_hash:
        raise ValueError('SECONDARY_PROFILE_MISMATCH')
    by_name = {node['metadata']['name']: node for node in nodes}
    if len(by_name) != len(nodes):
        raise ValueError('SECONDARY_NODE_IDENTITY_DRIFT')
    eligible, pool = 'flash-ticket.io/secondary-eligible', 'flash-ticket.io/secondary-pool'
    for name, node in by_name.items():
        labels = node['metadata'].get('labels', {})
        if name not in DATASTORES | APPLICATIONS and (eligible in labels or pool in labels):
            raise ValueError('SECONDARY_NODE_SCOPE_REJECTED')
    for name, binding in checkpoint['bindings'].items():
        if name not in by_name or binding.get('name') != name:
            raise ValueError('SECONDARY_NODE_IDENTITY_DRIFT')
        node = by_name[name]
        bound_node(node, binding)
        for taint in node.get('spec', {}).get('taints', []):
            if taint.get('effect') in ('NoSchedule', 'NoExecute') and not (
                    taint.get('key') == 'flash-ticket.io/dedicated' and taint.get('value') == 'datastore'
                    and taint.get('effect') == 'NoSchedule' and name in DATASTORES):
                raise ValueError('SECONDARY_NODE_TAINT_DRIFT')
        labels = node['metadata'].get('labels', {})
        if labels.get(eligible) != 'true' or (labels.get(pool) != 'limited' if name in DATASTORES else pool in labels):
            raise ValueError('SECONDARY_LABEL_DRIFT')
        if name in DATASTORES and (quantity(node['status']['allocatable']['cpu'], cpu=True) != 500
                or quantity(node['status']['allocatable']['memory']) != 3221225472):
            raise ValueError('SECONDARY_API_BUDGET_NOT_VERIFIED')


def protected_operation_path(path, operations):
    """Không đi qua symlink hoặc đọc bằng chứng mà user khác có thể thay thế."""
    if any(candidate.is_symlink() for candidate in (operations, *operations.parents)):
        raise ValueError('SECONDARY_CHECKPOINT_PATH_REJECTED')
    for candidate in (path, *path.parents):
        info = candidate.lstat()
        if stat.S_ISLNK(info.st_mode) or not (stat.S_ISREG(info.st_mode) or stat.S_ISDIR(info.st_mode)):
            raise ValueError('SECONDARY_CHECKPOINT_PATH_REJECTED')
        if os.name == 'posix' and (info.st_mode & 0o077 or info.st_uid not in (0, os.geteuid())):
            raise ValueError('SECONDARY_CHECKPOINT_PATH_REJECTED')
        if candidate == operations:
            return
    raise ValueError('SECONDARY_CHECKPOINT_PATH_REJECTED')


def check_secondary_files(root, state, release, app_root):
    metadata = load_json(root / 'capacity-profile.json')
    if not secondary_required(metadata, metadata.get('service')):
        return
    load_profile(release)
    profile_hash = hashlib.sha256((release / PROFILE_PATH).read_bytes()).hexdigest()
    operations = app_root / 'operations'
    if not operations.exists():
        raise ValueError('SECONDARY_ACTIVATION_REQUIRED')
    protected_operation_path(operations, operations)
    active = []
    for operation in operations.iterdir():
        if operation.is_symlink():
            raise ValueError('SECONDARY_CHECKPOINT_PATH_REJECTED')
        checkpoint_path = operation / 'checkpoint.json'
        if not checkpoint_path.exists():
            continue
        protected_operation_path(checkpoint_path, operations)
        checkpoint = load_json(checkpoint_path)
        if not isinstance(checkpoint, dict):
            raise ValueError('SECONDARY_CHECKPOINT_INVALID')
        if checkpoint.get('phase') == 'active':
            active.append((operation, checkpoint))
    if not active:
        raise ValueError('SECONDARY_ACTIVATION_REQUIRED')
    if len(active) != 1:
        raise ValueError('SECONDARY_ACTIVATION_AMBIGUOUS')
    operation, checkpoint = active[0]
    frozen = operation / 'bundle' / PROFILE_PATH
    protected_operation_path(frozen, operations)
    if hashlib.sha256(frozen.read_bytes()).hexdigest() != profile_hash:
        raise ValueError('SECONDARY_PROFILE_MISMATCH')
    check_secondary_admission(metadata, checkpoint, load_json(root / 'secondary-nodes.json')['items'],
        load_json(root / 'secondary-cluster.json')['metadata']['uid'], datastore_epoch(state), profile_hash)


def check_bootstrap(state, service, sha, epoch, phase):
    if phase == 'final':
        return
    path = state / 'maintenance-operation.json'
    if phase != 'bootstrap' or not (state.parent / 'maintenance').exists() or not path.exists():
        raise ValueError('CAPACITY_BOOTSTRAP_NOT_AUTHORIZED')
    operation = load_json(path)
    if (operation.get('phase') != 'active' or operation.get('sha') != sha
            or operation.get('epoch') != epoch or service not in operation.get('services', [])):
        raise ValueError('CAPACITY_BOOTSTRAP_OPERATION_MISMATCH')


def render_revision(root, release, state, service, sha, phase):
    name = selection(state)
    epoch = datastore_epoch(state)
    if phase not in ('final', 'bootstrap') or (phase == 'bootstrap' and name != 'k6-full-flow'):
        raise ValueError('CAPACITY_BOOTSTRAP_NOT_AUTHORIZED')
    check_bootstrap(state, service, sha, epoch['epoch'], phase)
    path = root / ('statefulset.json' if (root / 'statefulset.json').exists() else 'deployment.json')
    workload = load_json(path)
    pod = workload['spec']['template']['spec']
    if workload['kind'] == 'Deployment' and service != 'keycloak':
        old_strategy = {'type': 'RollingUpdate', 'rollingUpdate': {'maxUnavailable': 0, 'maxSurge': 1}}
        new_strategy = {'type': 'RollingUpdate', 'rollingUpdate': {'maxUnavailable': 0, 'maxSurge': '100%'}}
        bounded_strategy = {'type': 'RollingUpdate', 'rollingUpdate': {'maxUnavailable': 1, 'maxSurge': 0}}
        expected_affinity = {'requiredDuringSchedulingIgnoredDuringExecution': [{
            'labelSelector': {'matchLabels': {'app.kubernetes.io/name': service}},
            'namespaces': ['flash-ticket'], 'topologyKey': 'kubernetes.io/hostname'}]}
        if (workload['spec'].get('strategy') not in (old_strategy, new_strategy, bounded_strategy)
                or pod.get('affinity', {}).get('podAntiAffinity') not in (None, expected_affinity)):
            raise ValueError('CAPACITY_ROLLOUT_POLICY')
        workload['spec']['strategy'] = bounded_strategy if service in (
            'api-gateway', 'booking-service', 'payment-service', 'ticket-service',
            'event-service', 'user-service') else new_strategy
        pod.get('affinity', {}).pop('podAntiAffinity', None)
        if pod.get('affinity') == {}:
            pod.pop('affinity')
    config_path = root / 'configmap.json'
    config = load_json(config_path) if config_path.exists() else {'data': {}}
    secret_path = root / 'secret-env.json'
    secret = load_json(secret_path) if secret_path.exists() else {'data': {}}
    values = {key: base64.b64decode(value, validate=True).decode() for key, value in secret.get('data', {}).items()}
    combined = {**config.get('data', {}), **values}
    for key, expected in epoch['endpoints'].items():
        required_sql_endpoint = (service in ('event-service', 'booking-service', 'payment-service', 'ticket-service')
                                 and key in ('PG_RW_HOST', 'PG_RO_HOST'))
        if (required_sql_endpoint and key not in combined) or (key in combined and combined[key] != expected):
            raise ValueError('DATASTORE_ENDPOINT_EPOCH_MISMATCH')
    metadata = {'name': name, 'version': 2, 'phase': phase, 'service': service,
                'datastoreEpoch': epoch['epoch']}
    if name == 'baseline':
        save_json(path, workload)
        save_json(root / 'capacity-profile.json', metadata)
        return
    target = load_profile(release)['targets'][service]
    replicas = 1 if phase == 'bootstrap' else target['replicas']
    maximum = target.get('maxReplicas', replicas) if phase == 'final' else replicas
    metadata.update(replicas=replicas, minReplicas=replicas, maxReplicas=maximum,
                    writerMax=target['writerMax'], readerMax=target['readerMax'],
                    placementMode='secondary-preferred-v1' if service in SECONDARY_POLICY['services'] else 'application-v1')
    contract = capacity_contract(metadata, service)
    # Keycloak baseline dùng pool cũ; chỉ chuẩn hóa selector đã biết đó.
    if service == 'keycloak' and pod.get('nodeSelector') == {'flash-ticket.io/pool': 'application'}:
        pod['nodeSelector'] = dict(ROLE)
    check_placement(pod, contract, allow_previous=True)
    if service in ('event-service', 'booking-service', 'payment-service', 'ticket-service'):
        for key, bound in (('PG_WRITE_POOL_SIZE', target['writerMax']), ('PG_READ_POOL_SIZE', target['readerMax'])):
            if not re.fullmatch(r'[1-9][0-9]*', values.get(key, '')) or int(values[key]) != bound:
                raise ValueError(f'CAPACITY_POOL_EXPECTED_TARGET service={service} key={key} expected={bound}')
    workload['spec']['replicas'] = replicas
    placement = contract['placement']
    pod['nodeSelector'] = placement['nodeSelector']
    if placement['tolerations']:
        pod['tolerations'] = placement['tolerations']
        pod.setdefault('affinity', {})['nodeAffinity'] = placement['nodeAffinity']
    container = pod['containers'][0]
    container['resources'] = {
        'requests': {'cpu': str(target['cpuMilli']) + 'm', 'memory': str(target['memoryRequestMi']) + 'Mi'},
        'limits': {'memory': str(target['memoryLimitMi']) + 'Mi'}}
    for key, value in target.get('environment', {}).items():
        if key in values and values[key] != value:
            raise ValueError('CAPACITY_ENV_OVERRIDE')
        if config_path.exists():
            config['data'][key] = value
        else:
            entries = [entry for entry in container.get('env', []) if entry.get('name') != key]
            container['env'] = entries + [{'name': key, 'value': value}]
    if service == 'api-gateway':
        patch = load_json(release / 'deploy/k8s/profiles/k6-full-flow/gateway-runtime.patch.json')
        application = json.loads(config['data'].get('SPRING_APPLICATION_JSON', '{}'))
        webflux = application.setdefault('spring', {}).setdefault('cloud', {}).setdefault('gateway', {}).setdefault('server', {}).setdefault('webflux', {})
        webflux['routes'] = patch['routes']
        webflux.setdefault('httpclient', {}).setdefault('pool', {}).update(patch['httpclient']['pool'])
        config['data']['SPRING_APPLICATION_JSON'] = json.dumps(application, separators=(',', ':'))
    hpa_path = root / 'hpa.json'
    if hpa_path.exists():
        hpa = load_json(hpa_path)
        hpa['spec'].update(minReplicas=replicas, maxReplicas=maximum)
        if service == 'booking-service' and phase == 'final':
            hpa['spec']['metrics'] = [{'type': 'Resource', 'resource': {'name': 'cpu',
                'target': {'type': 'Utilization', 'averageUtilization': 60}}}]
            hpa['spec'].setdefault('behavior', {})['scaleUp'] = {
                'stabilizationWindowSeconds': 0, 'policies': [{'type': 'Pods', 'value': 2, 'periodSeconds': 30}]}
        save_json(hpa_path, hpa)
    save_json(path, workload)
    if config_path.exists():
        save_json(config_path, config)
    save_json(root / 'capacity-profile.json', metadata)


def main():
    try:
        if sys.argv[1:2] == ['authorize']:
            state, service, sha = sys.argv[2:]
            state = Path(state)
            check_bootstrap(state, service, sha, datastore_epoch(state)['epoch'], 'bootstrap')
            return 0
        operation, root, state, *rest = sys.argv[1:]
        root, state = Path(root), Path(state)
        if operation == 'render':
            release, service, sha, phase = rest
            render_revision(root, Path(release), state, service, sha, phase)
        elif operation == 'check' and not rest:
            check_revision_epoch(root, state)
        elif operation == 'secondary-required' and len(rest) == 1:
            metadata = load_json(root / 'capacity-profile.json') if (root / 'capacity-profile.json').exists() else {}
            print('required' if secondary_required(metadata, rest[0]) else 'skip')
        elif operation == 'secondary-check' and len(rest) == 2:
            check_secondary_files(root, state, Path(rest[0]), Path(rest[1]))
        else:
            raise ValueError('CAPACITY_COMMAND_INVALID')
    except (OSError, ValueError, KeyError, TypeError, IndexError, AttributeError) as error:
        message = str(error)
        # Chỉ log mã tĩnh hoặc tên/pool mong đợi đã allowlist, không log giá trị đầu vào.
        pool_error = re.fullmatch(r'CAPACITY_POOL_EXPECTED_TARGET service=(event-service|booking-service|payment-service|ticket-service) key=(PG_WRITE_POOL_SIZE|PG_READ_POOL_SIZE) expected=([1-9][0-9]*)', message)
        if pool_error or message in SECONDARY_ERRORS:
            print(message, file=sys.stderr)
        else:
            print('CAPACITY_PROFILE_REJECTED', file=sys.stderr)
        return 1
    return 0


if __name__ == '__main__':
    raise SystemExit(main())
