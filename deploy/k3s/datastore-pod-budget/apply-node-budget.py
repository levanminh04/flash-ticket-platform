"""Apply the FlashTicket pod budget on one datastore node."""

import argparse
import fcntl
import json
import os
from pathlib import Path
import shutil
import subprocess
import tempfile


NODES = {
    'ft176': ('10.80.1.147', ('postgres-standby',)),
    'ft197': ('10.100.1.11', ('postgres-primary',)),
    'ft205': ('10.100.1.13', ('mongodb', 'rabbitmq')),
    'ft254': ('10.100.1.12', ('redis',)),
}
KUBELET = Path('/var/lib/rancher/k3s/agent/etc/kubelet.conf.d/90-flash-ticket-secondary-budget.conf')
QUOTA = Path('/etc/systemd/system.control/kubepods.slice.d/50-CPUQuota.conf')
CGROUP = Path('/sys/fs/cgroup/kubepods.slice')
SNAPSHOTS = Path('/var/lib/flash-ticket-datastore-budget')
POD_MEMORY = 6_000_000_000


def run(*command):
    return subprocess.run(command, check=True, capture_output=True, text=True, timeout=90).stdout.strip()


def inspect_datastores(expected):
    containers = run('docker', 'ps', '--format', '{{.Names}}').splitlines()
    state = {}
    for service in expected:
        matches = [name for name in containers if f'-{service}-1' in name]
        if len(matches) != 1:
            raise ValueError(f'Unexpected container count for {service}')
        name = matches[0]
        identity = run('docker', 'inspect', '--format', '{{.State.Pid}}|{{.State.StartedAt}}', name)
        pid = identity.split('|')[0]
        if 'kubepods' in Path(f'/proc/{pid}/cgroup').read_text():
            raise ValueError(f'{service} is inside the pod cgroup')
        if service.startswith('postgres-'):
            result = run('docker', 'exec', '-u', 'postgres', name, 'psql', '-XAt', '-d', 'postgres',
                         '-v', 'ON_ERROR_STOP=1', '-c', 'SELECT pg_is_in_recovery()')
            if result != ('t' if service == 'postgres-standby' else 'f'):
                raise ValueError(f'Unexpected recovery role for {service}')
            view = 'pg_stat_wal_receiver' if service == 'postgres-standby' else 'pg_stat_replication'
            column = 'status' if service == 'postgres-standby' else 'state'
            query = f"SELECT count(*) FROM {view} WHERE {column} = 'streaming'"
            if service == 'postgres-primary':
                query += " AND sync_state IN ('sync', 'quorum')"
            count = run('docker', 'exec', '-u', 'postgres', name, 'psql', '-XAt', '-d', 'postgres',
                        '-v', 'ON_ERROR_STOP=1', '-c', query)
            if int(count) < 1:
                raise ValueError(f'No streaming replication for {service}')
        if service == 'mongodb':
            result = run('docker', 'exec', name, 'mongosh', '--quiet', '--eval', 'db.adminCommand({ping:1}).ok')
            if result.splitlines()[-1] != '1':
                raise ValueError('MongoDB ping failed')
        if service == 'rabbitmq':
            run('docker', 'exec', name, 'rabbitmq-diagnostics', '-q', 'ping')
        if service == 'redis':
            result = run('docker', 'exec', name, 'redis-cli', '--raw', 'PING')
            if result != 'PONG' and not result.startswith('NOAUTH '):
                raise ValueError('Redis did not respond to PING')
        state[service] = identity
    return state


def live_budget():
    cpu = (CGROUP / 'cpu.max').read_text().split()
    if len(cpu) != 2 or cpu[0] == 'max':
        raise ValueError('Expected a finite CPU quota')
    return tuple(map(int, cpu)), int((CGROUP / 'memory.max').read_text())


def write_file(path, content):
    fd, temporary = tempfile.mkstemp(prefix=f'.{path.name}.', dir=path.parent)
    try:
        with os.fdopen(fd, 'wb') as output:
            output.write(content)
            os.fchmod(output.fileno(), path.stat().st_mode & 0o777)
        os.replace(temporary, path)
    finally:
        Path(temporary).unlink(missing_ok=True)


def reload_agent(percent):
    run('systemctl', 'daemon-reload')
    run('systemctl', 'set-property', '--runtime', 'kubepods.slice', f'CPUQuota={percent}%')
    run('systemctl', 'restart', 'k3s-agent')
    run('systemctl', 'is-active', 'k3s-agent')


def update(node, mode, quota_file):
    ip, expected = NODES[node]
    addresses = json.loads(run('ip', '-json', 'address', 'show'))
    if ip not in {entry.get('local') for interface in addresses for entry in interface['addr_info']}:
        raise ValueError(f'Host address does not match {node}')
    if os.cpu_count() != 2:
        raise ValueError('Expected a two-vCPU node')
    run('systemctl', 'is-active', 'k3s-agent')
    memory = int(Path('/proc/meminfo').read_text().splitlines()[0].split()[1]) * 1024
    if memory <= POD_MEMORY:
        raise ValueError('Insufficient node memory')
    for path in (KUBELET, QUOTA):
        if not path.is_file() or path.is_symlink() or path.stat().st_uid != 0:
            raise ValueError(f'Unexpected managed file: {path}')

    previous = {path: path.read_bytes() for path in (KUBELET, QUOTA)}
    config = json.loads(previous[KUBELET])
    if config.get('kubeReserved') or config.get('reservedSystemCPUs'):
        raise ValueError('Existing Kubernetes CPU reservation needs review')
    remembered = dict(config['systemReserved'])
    budget = live_budget()
    identity = inspect_datastores(expected)
    print(json.dumps({'node': node, 'cpu': budget[0], 'memory': budget[1], 'datastores': list(identity)}), flush=True)
    if mode == 'check':
        return

    if remembered != {'cpu': '1500m', 'memory': str(memory - 3 * 1024**3)} or budget != ((50000, 100000), 3 * 1024**3):
        raise ValueError('Expected the live 500m / 3Gi budget before applying')
    if config.get('enforceNodeAllocatable') != ['pods']:
        raise ValueError('Expected pod-only allocatable enforcement')
    desired_quota = quota_file.read_bytes()
    if desired_quota.splitlines() != [b'[Slice]', b'CPUQuota=165%', b'CPUQuotaPeriodSec=100ms']:
        raise ValueError('Unexpected systemd quota file')
    backup = Path(tempfile.mkdtemp(prefix=f'{node}-', dir=SNAPSHOTS))
    for path in previous:
        shutil.copy2(path, backup / path.name)
    config['systemReserved'] = {'cpu': '350m', 'memory': str(memory - POD_MEMORY)}

    print(f'Restarting k3s-agent on {node}; backup {backup}', flush=True)
    try:
        write_file(KUBELET, (json.dumps(config, indent=2) + '\n').encode())
        write_file(QUOTA, desired_quota)
        reload_agent(165)
        cpu, mem = live_budget()
        if cpu != (165000, 100000) or abs(mem - POD_MEMORY) >= os.sysconf('SC_PAGE_SIZE'):
            raise ValueError(f'Unexpected effective pod budget: {cpu}, {mem}')
        if inspect_datastores(expected) != identity:
            raise ValueError('Datastore identity changed')
        print(json.dumps({'node': node, 'cpu': cpu, 'memory': mem, 'status': 'applied'}), flush=True)
    except (OSError, ValueError, subprocess.SubprocessError):
        for path, data in previous.items():
            write_file(path, data)
        reload_agent(50)
        if live_budget() != budget or inspect_datastores(expected) != identity:
            raise ValueError('Restored files but verification failed')
        print(f'Restored original budget on {node}', flush=True)
        raise


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('node', choices=NODES)
    parser.add_argument('mode', choices=('check', 'apply'))
    parser.add_argument('--quota-file', type=Path, default=Path(__file__).with_name('kubepods-cpu-quota.conf'))
    args = parser.parse_args()

    if args.mode == 'apply':
        SNAPSHOTS.mkdir(mode=0o700, exist_ok=True)
        with (SNAPSHOTS / 'apply.lock').open('a') as lock:
            fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
            update(args.node, args.mode, args.quota_file)
    else:
        update(args.node, args.mode, args.quota_file)
