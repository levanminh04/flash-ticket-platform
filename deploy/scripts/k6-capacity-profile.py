"""Bounded capacity renderer, called under deploy-k8s-service.sh's global flock.

Only local revision files are read/written; no network or credential output.
"""
import base64
import copy
import json
from pathlib import Path
import re
import sys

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
        expected_affinity = {'requiredDuringSchedulingIgnoredDuringExecution': [{
            'labelSelector': {'matchLabels': {'app.kubernetes.io/name': service}},
            'namespaces': ['flash-ticket'], 'topologyKey': 'kubernetes.io/hostname'}]}
        if (workload['spec'].get('strategy') not in (old_strategy, new_strategy)
                or pod.get('affinity', {}).get('podAntiAffinity') not in (None, expected_affinity)):
            raise ValueError('CAPACITY_ROLLOUT_POLICY')
        workload['spec']['strategy'] = new_strategy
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
                raise ValueError('CAPACITY_POOL_EXPECTED_TARGET')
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
        else:
            raise ValueError('CAPACITY_COMMAND_INVALID')
    except (OSError, ValueError, KeyError, TypeError):
        print('CAPACITY_PROFILE_REJECTED', file=sys.stderr)
        return 1
    return 0


if __name__ == '__main__':
    raise SystemExit(main())
