"""Bounded capacity renderer. Called under deploy-k8s-service.sh's global flock.

Only local revision files are read/written; no kubectl, network or credential output.
"""
import base64
import json
from pathlib import Path
import re
import sys

# Approval envelope, not an unrestricted profile language. A future revision needs review.
LIMITS = {
    'api-gateway': (4, 350, 512, 1024, 0, 0),
    'event-service': (4, 350, 512, 1024, 2, 4),
    'booking-service': (4, 600, 768, 1536, 10, 4),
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


def load_json(path):
    return json.loads(path.read_text(encoding='utf-8'))


def save_json(path, document):
    path.write_text(json.dumps(document, indent=2) + '\n', encoding='utf-8')


def load_profile(release):
    profile = load_json(release / 'deploy/k8s/profiles/k6-full-flow/profile.json')
    if profile.get('name') != 'k6-full-flow' or profile.get('version') != 1 or set(profile.get('targets', {})) != set(LIMITS):
        raise ValueError('CAPACITY_PROFILE_INVALID')
    for service, bounds in LIMITS.items():
        target = profile['targets'][service]
        if tuple(target.get(key, 0) for key in FIELDS) != bounds or any(type(target.get(key, 0)) is not int for key in FIELDS):
            raise ValueError('CAPACITY_PROFILE_BUDGET')
    return profile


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
        # Chỉ chuyển policy cũ đã biết; không che cấu hình rollout/placement sai.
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
    metadata = {'name': name, 'version': 1, 'phase': phase, 'service': service,
                'datastoreEpoch': epoch['epoch']}
    if name == 'baseline':
        save_json(path, workload)
        save_json(root / 'capacity-profile.json', metadata)
        return
    profile = load_profile(release)
    target = profile['targets'][service]
    allowed_selectors = (None, {}, ROLE)
    # Keycloak baseline dùng role pool cũ; chuẩn hóa role, không mở hostname pinning.
    if service == 'keycloak':
        allowed_selectors += ({'flash-ticket.io/pool': 'application'},)
    if (pod.get('nodeName') or pod.get('affinity', {}).get('nodeAffinity')
            or pod.get('nodeSelector') not in allowed_selectors):
        raise ValueError('CAPACITY_NODE_PINNING')
    if service in ('event-service', 'booking-service', 'payment-service', 'ticket-service'):
        for key, bound in (('PG_WRITE_POOL_SIZE', target['writerMax']), ('PG_READ_POOL_SIZE', target['readerMax'])):
            if not re.fullmatch(r'[1-9][0-9]*', values.get(key, '')) or int(values[key]) != bound:
                raise ValueError('CAPACITY_POOL_EXPECTED_TARGET')
    replicas = 1 if phase == 'bootstrap' else target['replicas']
    workload['spec']['replicas'] = replicas
    pod['nodeSelector'] = dict(ROLE)
    container = pod['containers'][0]
    container['resources'] = {
        'requests': {'cpu': str(target['cpuMilli']) + 'm', 'memory': str(target['memoryRequestMi']) + 'Mi'},
        'limits': {'memory': str(target['memoryLimitMi']) + 'Mi'}}
    environment = target.get('environment', {})
    for key, value in environment.items():
        if key in values and values[key] != value:
            raise ValueError('CAPACITY_ENV_OVERRIDE')
        if config_path.exists():
            config['data'][key] = value
        else:
            entries = [entry for entry in container.get('env', []) if entry.get('name') != key]
            entries.append({'name': key, 'value': value})
            container['env'] = entries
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
        hpa['spec'].update(minReplicas=replicas, maxReplicas=replicas)
        save_json(hpa_path, hpa)
    save_json(path, workload)
    if config_path.exists():
        save_json(config_path, config)
    metadata.update(replicas=replicas, writerMax=target['writerMax'], readerMax=target['readerMax'])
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
        # Không đưa nội dung config/Secret hoặc exception thô vào CI log.
        print('CAPACITY_PROFILE_REJECTED', file=sys.stderr)
        return 1
    return 0


if __name__ == '__main__':
    raise SystemExit(main())
