"""Bounded, host-local pod budget. Linux/root required for CLI mutations.

No SSH, Kubernetes credentials, datastore env or business writes. The controller
must separately verify the bound API configz, Node Ready and Allocatable.
"""
import argparse
import base64
import contextlib
import datetime
import json
import os
from pathlib import Path
import re
import runpy
import shlex
import socket
import subprocess
import sys
import tempfile
import time

ROOT = Path('/')
STATE = 'opt/flash-ticket-infra/state/secondary-pod-budget'
KUBELET_FILE = 'var/lib/rancher/k3s/agent/etc/kubelet.conf.d/90-flash-ticket-secondary-budget.conf'
QUOTA_DIRS = ('etc/systemd/system.control/kubepods.slice.d',
              'run/systemd/system.control/kubepods.slice.d', 'run/systemd/transient/kubepods.slice.d')
PERSISTENT_QUOTA_FILE = QUOTA_DIRS[0] + '/50-CPUQuota.conf'
POLICY = runpy.run_path(str(Path(__file__).with_name('k6-capacity-profile.py')))


def _run(args, input_text=None):
    try:
        return subprocess.run(args, input=input_text, check=True, capture_output=True, encoding='utf-8', timeout=45).stdout
    except (OSError, subprocess.SubprocessError):
        # Không chuyển raw stderr của Docker/systemd vào nhật ký.
        raise ValueError('NODE_COMMAND_FAILED') from None


@contextlib.contextmanager
def _node_lock():
    import fcntl  # Linux only; tests replace the OS boundary on Windows.
    directory = ROOT / STATE
    directory.mkdir(parents=True, exist_ok=True, mode=0o700)
    with (directory / 'node.lock').open('a') as lock:
        fcntl.flock(lock, fcntl.LOCK_EX)
        yield


def _write(path, data, mode=0o600):
    path.parent.mkdir(parents=True, exist_ok=True, mode=0o700)
    with tempfile.NamedTemporaryFile(dir=path.parent, delete=False) as stream:
        temporary = Path(stream.name)
        stream.write(data)
    try:
        temporary.chmod(mode)
        temporary.replace(path)
    finally:
        temporary.unlink(missing_ok=True)


def _snapshot_path(directory):
    directory = Path(directory)
    if directory.is_symlink() or not directory.resolve().is_relative_to((ROOT / STATE).resolve()):
        raise ValueError('NODE_SNAPSHOT_PATH_REJECTED')
    if directory.resolve() == (ROOT / STATE).resolve():
        raise ValueError('NODE_SNAPSHOT_PATH_REJECTED')
    return directory / 'snapshot.json'


def _owned_files():
    paths = {ROOT / KUBELET_FILE, ROOT / PERSISTENT_QUOTA_FILE}
    for relative in QUOTA_DIRS:
        paths.update((ROOT / relative).glob('*CPUQuota*.conf'))
    result = {}
    for path in paths:
        if path.is_symlink():
            raise ValueError('NODE_OWNED_FILE_SYMLINK')
        result[path.relative_to(ROOT).as_posix()] = ({'data': base64.b64encode(path.read_bytes()).decode(),
            'mode': path.stat().st_mode & 0o777} if path.exists() else None)
    return result


def budget_config(capacity_cpu_milli: int, capacity_memory_bytes: int, policy: dict) -> dict:
    if (policy.get('name') != 'k6-full-flow' or type(policy.get('version')) is not int
            or policy['version'] != 2 or policy.get('secondaryWorkloads') != POLICY['SECONDARY_POLICY']):
        raise ValueError('NODE_BUDGET_POLICY_REJECTED')
    if (type(capacity_cpu_milli) is not int or type(capacity_memory_bytes) is not int
            or capacity_cpu_milli <= 500 or capacity_memory_bytes <= 3221225472):
        raise ValueError('NODE_CAPACITY_REJECTED')
    return {'apiVersion': 'kubelet.config.k8s.io/v1beta1', 'kind': 'KubeletConfiguration',
            'systemReserved': {'cpu': str(capacity_cpu_milli - 500) + 'm',
                               'memory': str(capacity_memory_bytes - 3221225472)},
            'enforceNodeAllocatable': ['pods']}


def inspect_node() -> dict:
    controllers = (ROOT / 'sys/fs/cgroup/cgroup.controllers').read_text().split()
    if not {'cpu', 'memory'}.issubset(controllers):
        raise ValueError('NODE_CGROUP_V2_REQUIRED')
    group = ROOT / 'sys/fs/cgroup/kubepods.slice'
    quota, period = (group / 'cpu.max').read_text().split()
    properties = dict(line.split('=', 1) for line in _run([
        'systemctl', 'show', 'kubepods.slice', '--property=ActiveState', '--property=CPUQuotaPerSecUSec']).splitlines() if '=' in line)
    if properties.get('ActiveState') != 'active':
        raise ValueError('NODE_POD_SLICE_NOT_ACTIVE')
    agent_pid = _run(['systemctl', 'show', 'k3s-agent', '--property=MainPID', '--value']).strip()
    if not agent_pid.isdigit() or int(agent_pid) <= 0:
        raise ValueError('NODE_AGENT_CGROUP_REQUIRED')
    agent_group = (ROOT / f'proc/{agent_pid}/cgroup').read_text().strip()
    if '/kubepods' in agent_group or not agent_group.startswith('0::/'):
        raise ValueError('NODE_AGENT_CGROUP_REJECTED')
    memory = next(line.split()[1] for line in (ROOT / 'proc/meminfo').read_text().splitlines() if line.startswith('MemTotal:'))
    addresses = json.loads(_run(['ip', '-j', 'address']))
    datastores = []
    for container in _run(['docker', 'ps', '-q']).split():
        state = json.loads(_run(['docker', 'inspect', '--format', '{{json .State}}', container]))
        name = _run(['docker', 'inspect', '--format', '{{.Name}}', container]).strip()
        pid = state.get('Pid', 0)
        group_path = (ROOT / f'proc/{pid}/cgroup').read_text().strip() if pid else ''
        health = state.get('Health', {})
        status = health.get('Status', 'unknown')
        end = (health.get('Log') or [{}])[-1].get('End')
        # Chỉ fallback khi Docker không có Health; không che unhealthy/starting.
        if not health and state.get('Status') == 'running' and any(
                kind in name for kind in ('postgres', 'rabbitmq', 'mongodb', 'redis')):
            if 'postgres' in name:
                # Chỉ kiểm server nhận kết nối, không ghi SQL hoặc đổi auth.
                _run(['docker', 'exec', '--user', 'postgres', container, 'pg_isready'])
            elif 'rabbitmq' in name:
                _run(['docker', 'exec', container, 'rabbitmq-diagnostics', '-q', 'ping'])
            elif 'mongodb' in name:
                reply = _run(['docker', 'exec', container, 'mongosh', '--quiet', '--eval',
                              'JSON.stringify(db.adminCommand({ping:1}))'])
                if json.loads(reply).get('ok') != 1:
                    raise ValueError('DATASTORE_HEALTH_PROBE_FAILED')
            elif 'redis' in name:
                mounts = json.loads(_run(['docker', 'inspect', '--format', '{{json .Mounts}}', container]))
                configs = [ROOT / item['Source'].lstrip('/') / 'redis.conf' for item in mounts
                           if item.get('Type') == 'bind' and item.get('Destination') == '/run/redis'
                           and item.get('RW') is False]
                if len(configs) != 1:
                    raise ValueError('REDIS_PROBE_CONFIG_REQUIRED')
                directives = [shlex.split(line, comments=True) for line in configs[0].read_text().splitlines()]
                passwords = [line[1] for line in directives if len(line) == 2 and line[0] == 'requirepass']
                if len(passwords) != 1 or not passwords[0] or '\n' in passwords[0] or '\r' in passwords[0]:
                    raise ValueError('REDIS_PROBE_CONFIG_REQUIRED')
                # Dùng config đang mount; secret chỉ qua stdin, không argv/env/nhật ký.
                reply = _run(['docker', 'exec', '-i', container, 'redis-cli', '--raw', '-e', '--askpass', 'PING'],
                             input_text=passwords[0] + '\n')
                if reply.strip() != 'PONG':
                    raise ValueError('DATASTORE_HEALTH_PROBE_FAILED')
            status, end = 'probe-ok', datetime.datetime.now(datetime.timezone.utc).isoformat()
        datastores.append({'name': name, 'pid': pid, 'startedAt': state.get('StartedAt'),
            'status': state.get('Status'), 'health': status, 'healthEnd': end, 'cgroup': group_path})
    return {'hostname': socket.gethostname(), 'internalIPs': sorted({item['local'] for interface in addresses
            for item in interface.get('addr_info', []) if item.get('family') == 'inet' and item.get('scope') == 'global'}),
            'agentCgroup': agent_group,
            'cpuMilli': (os.cpu_count() or 0) * 1000, 'memoryBytes': int(memory) * 1024,
            'cpuQuota': quota, 'cpuPeriod': int(period), 'memoryMax': (group / 'memory.max').read_text().strip(),
            'memoryCurrent': int((group / 'memory.current').read_text()),
            'datastores': datastores}


def _health_fresh(datastore):
    try:
        stamp = datetime.datetime.fromisoformat(datastore['healthEnd'].replace('Z', '+00:00'))
        return -30 <= (datetime.datetime.now(datetime.timezone.utc) - stamp).total_seconds() <= 180
    except (KeyError, AttributeError, TypeError, ValueError):
        return False


def _check_host(policy, facts):
    binding = policy.get('nodeBinding', {})
    if (binding.get('name') not in ('ft176', 'ft197', 'ft205', 'ft254')
            or not re.fullmatch(r'[a-f0-9-]{36}', binding.get('uid', ''))
            or binding.get('internalIP') not in facts['internalIPs']
            or binding.get('capacityCpuMilli') != facts['cpuMilli']
            or binding.get('capacityMemoryBytes') != facts['memoryBytes']):
        raise ValueError('NODE_BINDING_MISMATCH')
    config = budget_config(facts['cpuMilli'], facts['memoryBytes'], policy)
    effective = binding.get('kubeletConfig', {})
    if (effective.get('cgroupDriver') != 'systemd' or effective.get('cgroupsPerQOS') is not True
            or effective.get('enforceNodeAllocatable') != ['pods'] or effective.get('cgroupRoot') not in (None, '', '/')
            or effective.get('kubeReserved') or effective.get('kubeReservedCgroup') or effective.get('systemReservedCgroup')
            or 'memory.available' in effective.get('evictionHard', {}) or effective.get('evictionSoft')):
        raise ValueError('NODE_RESERVATION_DRIFT')
    owned = ROOT / KUBELET_FILE
    if effective.get('systemReserved') and not (owned.is_file() and json.loads(owned.read_text()) == config
            and effective['systemReserved'] == config['systemReserved']):
        raise ValueError('NODE_RESERVATION_DRIFT')
    if facts['memoryCurrent'] >= 3221225472:
        raise ValueError('NODE_POD_MEMORY_ALREADY_ABOVE_BUDGET')
    if not facts['datastores']:
        raise ValueError('DATASTORE_HEALTH_REQUIRED')
    for datastore in facts['datastores']:
        if '/kubepods' in datastore['cgroup']:
            raise ValueError('DATASTORE_CGROUP_REJECTED')
        if datastore['status'] != 'running' or datastore['health'] not in ('healthy', 'probe-ok'):
            raise ValueError('DATASTORE_HEALTH_PROBE_REQUIRED')
        if not _health_fresh(datastore):
            raise ValueError('DATASTORE_HEALTH_STALE')
    return config


def verify_budget(policy: dict) -> dict:
    facts = inspect_node()
    _check_host(policy, facts)
    if (facts['cpuQuota'] == 'max' or int(facts['cpuQuota']) * 1000 != facts['cpuPeriod'] * 500
            or facts['memoryMax'] != '3221225472'):
        raise ValueError('NODE_QUOTA_NOT_ENFORCED')
    files = _owned_files()
    persistent = files.get(PERSISTENT_QUOTA_FILE)
    if not persistent or not re.search(rb'^CPUQuota=50(?:\.0+)?%\s*$', base64.b64decode(persistent['data']), re.M):
        raise ValueError('NODE_QUOTA_NOT_PERSISTED')
    return {'hostVerified': True, 'apiVerified': False, 'node': policy['nodeBinding']['name'], 'facts': facts}


def _same_datastores(before, after):
    return ({(x['name'], x['pid'], x['startedAt']) for x in before} == {
        (x['name'], x['pid'], x['startedAt']) for x in after}
        and all(x['status'] == 'running' and x['health'] in ('healthy', 'probe-ok')
                and '/kubepods' not in x['cgroup'] and _health_fresh(x) for x in after))


def _wait_state(check):
    # Kubelet cập nhật parent cgroup bất đồng bộ; chỉ chờ đọc, không restart lại.
    for attempt in range(60):
        try:
            return check()
        except ValueError as error:
            if str(error) not in ('NODE_QUOTA_NOT_ENFORCED', 'NODE_POD_SLICE_NOT_ACTIVE') or attempt == 59:
                raise
            time.sleep(2)


def _rollback(path):
    saved = json.loads(path.read_text())
    before, expected = saved['beforeFiles'], saved.get('afterFiles', {})
    current = _owned_files()
    if saved.get('status') == 'rolled-back':
        return {'rolledBack': True}
    if not expected or current != expected:
        raise ValueError('NODE_ROLLBACK_CONFLICT')
    _run(['systemctl', 'set-property', 'kubepods.slice', 'CPUQuota='])
    # Chỉ khôi phục các file của thao tác; không revert cả slice/unit.
    for relative in set(current) | set(before) | set(_owned_files()):
        target = ROOT / relative
        value = before.get(relative)
        if value is None:
            target.unlink(missing_ok=True)
        else:
            _write(target, base64.b64decode(value['data'], validate=True), value['mode'])
    _run(['systemctl', 'daemon-reload'])
    _run(['systemctl', 'restart', 'k3s-agent'])
    def restored():
        facts = inspect_node()
        if not _same_datastores(saved['beforeFacts']['datastores'], facts['datastores']):
            raise ValueError('NODE_ROLLBACK_NOT_VERIFIED')
        if facts['cpuQuota'] != saved['beforeFacts']['cpuQuota'] or facts['memoryMax'] != saved['beforeFacts']['memoryMax']:
            raise ValueError('NODE_QUOTA_NOT_ENFORCED')
        return facts
    _wait_state(restored)
    saved['status'] = 'rolled-back'
    _write(path, (json.dumps(saved, indent=2) + '\n').encode())
    return {'rolledBack': True, 'node': saved['policy']['nodeBinding']['name']}


def rollback_budget(snapshot_dir: Path) -> dict:
    path = _snapshot_path(snapshot_dir)
    with _node_lock():
        return _rollback(path)


def apply_budget(policy: dict, snapshot_dir: Path) -> dict:
    path = _snapshot_path(snapshot_dir)
    with _node_lock():
        if path.exists():
            saved = json.loads(path.read_text())
            if saved.get('status') != 'applied' or saved.get('policy') != policy:
                raise ValueError('NODE_SNAPSHOT_ALREADY_EXISTS')
            result = verify_budget(policy)
            if not _same_datastores(saved['beforeFacts']['datastores'], result['facts']['datastores']):
                raise ValueError('DATASTORE_RESTARTED')
            return result
        facts = inspect_node()
        config = _check_host(policy, facts)
        if facts['cpuQuota'] != 'max':
            raise ValueError('NODE_EXISTING_QUOTA_REQUIRES_REVIEW')
        before = _owned_files()
        if any(before.get(name) is not None for name in (KUBELET_FILE, PERSISTENT_QUOTA_FILE)):
            raise ValueError('NODE_EXISTING_DROPIN_REQUIRES_REVIEW')
        saved = {'format': 1, 'status': 'started', 'policy': policy, 'beforeFiles': before, 'beforeFacts': facts}
        path.parent.mkdir(parents=True, exist_ok=True, mode=0o700)
        if path.is_symlink():
            raise ValueError('NODE_SNAPSHOT_PATH_REJECTED')
        _write(path, (json.dumps(saved, indent=2) + '\n').encode())
        try:
            _write(ROOT / KUBELET_FILE, (json.dumps(config, indent=2) + '\n').encode())
            # Slice transient chỉ được set-property ghi vào /run; persist riêng trong /etc.
            _write(ROOT / PERSISTENT_QUOTA_FILE, b'[Slice]\nCPUQuota=50%\n')
            _run(['systemctl', 'daemon-reload'])
            _run(['systemctl', 'set-property', 'kubepods.slice', 'CPUQuota=50%'])
            saved['afterFiles'] = _owned_files()
            _write(path, (json.dumps(saved, indent=2) + '\n').encode())
            _run(['systemctl', 'restart', 'k3s-agent'])
            result = _wait_state(lambda: verify_budget(policy))
            if not _same_datastores(facts['datastores'], result['facts']['datastores']):
                raise ValueError('DATASTORE_RESTARTED')
            saved['status'] = 'applied'
            _write(path, (json.dumps(saved, indent=2) + '\n').encode())
            return result
        except (OSError, ValueError):
            # Nếu setter thất bại một phần, ghi lại đúng artifact do setter vừa tạo.
            if 'afterFiles' not in saved:
                saved['afterFiles'] = _owned_files()
                _write(path, (json.dumps(saved, indent=2) + '\n').encode())
            try:
                _rollback(path)
            except (OSError, ValueError):
                raise ValueError('NODE_APPLY_FAILED_ROLLBACK_NEEDS_INPUT') from None
            raise ValueError('NODE_APPLY_FAILED_ROLLED_BACK') from None


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('action', choices=('inspect', 'apply', 'verify', 'rollback'))
    parser.add_argument('--release', type=Path)
    parser.add_argument('--binding', type=Path)
    parser.add_argument('--snapshot-dir', type=Path)
    args = parser.parse_args()
    try:
        if sys.platform != 'linux' or os.geteuid() != 0:
            raise ValueError('NODE_LINUX_ROOT_REQUIRED')
        os.umask(0o077)
        if args.action == 'inspect':
            result = inspect_node()
        elif args.action == 'rollback':
            result = rollback_budget(args.snapshot_dir)
        else:
            if not args.release or not args.binding:
                raise ValueError('NODE_POLICY_BINDING_REQUIRED')
            policy = POLICY['load_profile'](args.release)
            policy['nodeBinding'] = json.loads(args.binding.read_text(encoding='utf-8'))
            result = apply_budget(policy, args.snapshot_dir) if args.action == 'apply' else verify_budget(policy)
        print(json.dumps(result))
        return 0
    except (OSError, ValueError, KeyError, TypeError, StopIteration):
        print('NODE_BUDGET_REJECTED', file=sys.stderr)
        return 1


if __name__ == '__main__':
    raise SystemExit(main())
