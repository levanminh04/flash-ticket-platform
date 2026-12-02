"""Host budget contracts using real temp files; never changes a real host."""
import base64
import contextlib
import copy
import datetime
import importlib.util
import json
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest
from unittest import mock

REPO = Path(__file__).resolve().parents[2]
HELPER = REPO / 'deploy/scripts/datastore-pod-budget.py'


class HostFixture:
    def __init__(self, root):
        self.root = root
        self.changes = []
        self.fail_restart = False
        self.delay_memory = 0
        self.pending_memory = None
        self.unhealthy = False
        self.capacity = 8153923584
        self.pid = 42
        self.write('proc/meminfo', 'MemTotal: 7962816 kB\n')
        self.write('proc/42/cgroup', '0::/system.slice/docker-fixture.scope\n')
        self.write('proc/43/cgroup', '0::/system.slice/k3s-agent.service\n')
        self.write('sys/fs/cgroup/cgroup.controllers', 'cpu memory pids\n')
        self.write('sys/fs/cgroup/kubepods.slice/cpu.max', 'max 100000\n')
        self.write('sys/fs/cgroup/kubepods.slice/memory.max', str(self.capacity))
        self.write('sys/fs/cgroup/kubepods.slice/memory.current', '134217728')

    def write(self, name, value):
        path = self.root / name
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(value, encoding='utf-8')

    def run(self, args):
        if args == ['ip', '-j', 'address']:
            return json.dumps([{'addr_info': [{'family': 'inet', 'scope': 'global', 'local': '10.80.1.147'}]}])
        if args == ['systemctl', 'show', 'kubepods.slice', '--property=ActiveState', '--property=CPUQuotaPerSecUSec']:
            if self.pending_memory is not None:
                self.delay_memory -= 1
                if self.delay_memory <= 0:
                    self.write('sys/fs/cgroup/kubepods.slice/memory.max', self.pending_memory)
                    self.pending_memory = None
            quota = (self.root / 'sys/fs/cgroup/kubepods.slice/cpu.max').read_text().split()[0]
            return 'ActiveState=active\nCPUQuotaPerSecUSec=' + ('infinity' if quota == 'max' else '500ms') + '\n'
        if args == ['systemctl', 'show', 'k3s-agent', '--property=MainPID', '--value']:
            return '43\n'
        if args == ['docker', 'ps', '-q']:
            return 'fixture-container\n'
        if args == ['docker', 'inspect', '--format', '{{json .State}}', 'fixture-container']:
            return json.dumps({'Pid': self.pid, 'StartedAt': '2026-11-30T11:04:43Z', 'Status': 'running',
                'Health': {'Status': 'unhealthy' if self.unhealthy else 'healthy', 'Log': [{
                    'End': datetime.datetime.now(datetime.timezone.utc).isoformat()}]}})
        if args == ['docker', 'inspect', '--format', '{{.Name}}', 'fixture-container']:
            return '/datastore-fixture\n'
        if args[:3] == ['systemctl', 'set-property', 'kubepods.slice']:
            self.changes.append(list(args))
            quota = '50000' if args[3] == 'CPUQuota=50%' else 'max'
            self.write('sys/fs/cgroup/kubepods.slice/cpu.max', quota + ' 100000\n')
            self.write('etc/systemd/system.control/kubepods.slice.d/50-CPUQuota.conf', '[Slice]\n' + args[3] + '\n')
            return ''
        if args == ['systemctl', 'restart', 'k3s-agent']:
            self.changes.append(list(args))
            if self.fail_restart:
                self.fail_restart = False
                raise ValueError('NODE_COMMAND_FAILED')
            config = self.root / 'var/lib/rancher/k3s/agent/etc/kubelet.conf.d/90-flash-ticket-secondary-budget.conf'
            memory = self.capacity - int(json.loads(config.read_text())['systemReserved']['memory']) if config.exists() else self.capacity
            if self.delay_memory:
                self.pending_memory = str(memory)
            else:
                self.write('sys/fs/cgroup/kubepods.slice/memory.max', str(memory))
            return ''
        if args == ['systemctl', 'daemon-reload']:
            self.changes.append(list(args))
            return ''
        raise AssertionError('Unexpected host command: ' + repr(args))


class NodeBudgetTests(unittest.TestCase):
    def setUp(self):
        if not HELPER.is_file():
            self.fail('datastore-pod-budget implementation is missing')
        spec = importlib.util.spec_from_file_location('node_budget', HELPER)
        self.module = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(self.module)
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)
        self.host = HostFixture(self.root)
        self.addCleanup(mock.patch.stopall)
        mock.patch.object(self.module, 'ROOT', self.root).start()
        mock.patch.object(self.module, '_run', side_effect=self.host.run).start()
        mock.patch.object(self.module.os, 'cpu_count', return_value=2).start()
        self.real_lock = self.module._node_lock
        mock.patch.object(self.module, '_node_lock', return_value=contextlib.nullcontext()).start()
        self.policy = json.loads((REPO / 'deploy/k8s/profiles/k6-full-flow/profile.json').read_text())
        self.policy['nodeBinding'] = {'name': 'ft176', 'uid': '11111111-2222-3333-4444-555555555555',
            'internalIP': '10.80.1.147', 'capacityCpuMilli': 2000, 'capacityMemoryBytes': self.host.capacity,
            'kubeletConfig': {'cgroupDriver': 'systemd', 'cgroupsPerQOS': True,
                'enforceNodeAllocatable': ['pods'], 'evictionHard': {'imagefs.available': '5%', 'nodefs.available': '5%'}}}
        self.snapshot = self.root / 'opt/flash-ticket-infra/state/secondary-pod-budget/op-1'

    def test_reservations_leave_exact_reviewed_cpu_and_memory(self):
        config = self.module.budget_config(2000, 8589934592, self.policy)
        self.assertEqual(config['systemReserved'], {'cpu': '1500m', 'memory': '5368709120'})
        self.assertEqual(config['enforceNodeAllocatable'], ['pods'])
        self.assertNotIn('cgroupRoot', config)
        self.assertNotIn('evictionHard', config)
        self.assertNotIn('kubeReservedCgroup', config)

    def test_capacity_and_budget_input_fail_closed(self):
        for cpu, memory in ((500, 8589934592), (2000, 3221225472), (True, 8589934592)):
            with self.subTest(cpu=cpu, memory=memory), self.assertRaises(ValueError):
                self.module.budget_config(cpu, memory, self.policy)
        forged = copy.deepcopy(self.policy)
        forged['secondaryWorkloads']['budget']['cpuMilli'] = 600
        with self.assertRaises(ValueError):
            self.module.budget_config(2000, 8589934592, forged)

    def test_inspection_reports_only_health_and_cgroup_facts(self):
        facts = self.module.inspect_node()
        self.assertEqual(facts['cpuMilli'], 2000)
        self.assertEqual(facts['memoryBytes'], 8153923584)
        self.assertEqual(facts['internalIPs'], ['10.80.1.147'])
        self.assertEqual(facts['datastores'][0]['pid'], 42)
        self.assertNotIn('Log', json.dumps(facts))
        self.assertNotIn('Config', json.dumps(facts))
        self.assertFalse(self.host.changes)

    def test_agent_under_pod_cap_is_rejected_before_any_config_change(self):
        self.host.write('proc/43/cgroup', '0::/kubepods.slice/agent.scope\n')
        with self.assertRaisesRegex(ValueError, 'AGENT_CGROUP'):
            self.module.apply_budget(self.policy, self.snapshot)
        self.assertFalse(self.host.changes)
        self.assertFalse((self.snapshot / 'snapshot.json').exists())

    def test_datastore_in_pod_hierarchy_is_rejected_before_mutation(self):
        self.host.write('proc/42/cgroup', '0::/kubepods.slice/burstable/datastore\n')
        with self.assertRaisesRegex(ValueError, 'DATASTORE_CGROUP'):
            self.module.apply_budget(self.policy, self.snapshot)
        self.assertFalse(self.host.changes)
        self.assertFalse((self.snapshot / 'snapshot.json').exists())

    def test_wrong_binding_or_reservation_rejected_before_mutation(self):
        for field, value in (('internalIP', '10.99.1.1'), ('capacityCpuMilli', 4000),
                             ('capacityMemoryBytes', 8589934592), ('name', 'ft84')):
            policy = copy.deepcopy(self.policy)
            policy['nodeBinding'][field] = value
            with self.subTest(field=field), self.assertRaises(ValueError):
                self.module.apply_budget(policy, self.snapshot)
        policy = copy.deepcopy(self.policy)
        policy['nodeBinding']['kubeletConfig']['systemReserved'] = {'cpu': '200m'}
        with self.assertRaises(ValueError):
            self.module.apply_budget(policy, self.snapshot)
        self.assertFalse(self.host.changes)

    def test_unhealthy_or_unknown_cpu_quota_rejected_before_mutation(self):
        self.host.unhealthy = True
        with self.assertRaises(ValueError):
            self.module.apply_budget(self.policy, self.snapshot)
        self.host.unhealthy = False
        self.host.write('sys/fs/cgroup/kubepods.slice/cpu.max', '25000 100000\n')
        with self.assertRaises(ValueError):
            self.module.apply_budget(self.policy, self.snapshot)
        self.assertFalse(self.host.changes)

    def test_apply_persists_exact_budget_and_is_idempotent(self):
        result = self.module.apply_budget(self.policy, self.snapshot)
        self.assertTrue(result['hostVerified'])
        config = self.root / 'var/lib/rancher/k3s/agent/etc/kubelet.conf.d/90-flash-ticket-secondary-budget.conf'
        self.assertEqual(json.loads(config.read_text())['systemReserved'], {'cpu': '1500m', 'memory': '4932698112'})
        self.assertEqual((self.root / 'sys/fs/cgroup/kubepods.slice/cpu.max').read_text().strip(), '50000 100000')
        self.assertEqual((self.root / 'sys/fs/cgroup/kubepods.slice/memory.max').read_text(), '3221225472')
        self.assertEqual(self.host.changes[0], ['systemctl', 'set-property', 'kubepods.slice', 'CPUQuota=50%'])
        count = len(self.host.changes)
        self.module.apply_budget(self.policy, self.snapshot)
        self.assertEqual(len(self.host.changes), count)
        self.assertEqual(self.host.pid, 42)

    def test_failure_restores_owned_files_without_reverting_other_units(self):
        self.host.fail_restart = True
        unrelated = self.root / 'etc/systemd/system/kubepods.slice.d/unrelated.conf'
        self.host.write(str(unrelated.relative_to(self.root)), '[Slice]\nCPUWeight=200\n')
        with self.assertRaises(ValueError):
            self.module.apply_budget(self.policy, self.snapshot)
        self.assertEqual(unrelated.read_text(), '[Slice]\nCPUWeight=200\n')
        self.assertFalse((self.root / 'var/lib/rancher/k3s/agent/etc/kubelet.conf.d/90-flash-ticket-secondary-budget.conf').exists())
        self.assertFalse((self.root / 'etc/systemd/system.control/kubepods.slice.d/50-CPUQuota.conf').exists())
        self.assertEqual((self.root / 'sys/fs/cgroup/kubepods.slice/cpu.max').read_text().split()[0], 'max')
        self.assertFalse(any('revert' in args or 'docker' in args or 'reboot' in args for args in self.host.changes))

    def test_manual_rollback_preserves_foreign_edits(self):
        self.module.apply_budget(self.policy, self.snapshot)
        config = self.root / 'var/lib/rancher/k3s/agent/etc/kubelet.conf.d/90-flash-ticket-secondary-budget.conf'
        config.write_text('{}')
        with self.assertRaisesRegex(ValueError, 'ROLLBACK_CONFLICT'):
            self.module.rollback_budget(self.snapshot)
        self.assertEqual(config.read_text(), '{}')

    def test_verify_rejects_quota_overwritten_by_runtime(self):
        self.module.apply_budget(self.policy, self.snapshot)
        self.host.write('sys/fs/cgroup/kubepods.slice/cpu.max', 'max 100000\n')
        with self.assertRaisesRegex(ValueError, 'QUOTA'):
            self.module.verify_budget(self.policy)

    def test_rollback_does_not_claim_success_when_datastore_health_degrades(self):
        self.module.apply_budget(self.policy, self.snapshot)
        self.host.unhealthy = True
        with self.assertRaises(ValueError):
            self.module.rollback_budget(self.snapshot)
        self.assertNotEqual(json.loads((self.snapshot / 'snapshot.json').read_text())['status'], 'rolled-back')

    def test_rollback_requires_fresh_health_not_a_stale_healthy_log(self):
        self.module.apply_budget(self.policy, self.snapshot)
        original = self.host.run
        def stale_health(args):
            result = original(args)
            if args[:4] == ['docker', 'inspect', '--format', '{{json .State}}']:
                state = json.loads(result)
                state['Health']['Log'][-1]['End'] = '2020-01-01T00:00:00Z'
                return json.dumps(state)
            return result
        with mock.patch.object(self.module, '_run', side_effect=stale_health), self.assertRaises(ValueError):
            self.module.rollback_budget(self.snapshot)
        self.assertNotEqual(json.loads((self.snapshot / 'snapshot.json').read_text())['status'], 'rolled-back')

    def test_persistent_wrong_quota_is_not_accepted_as_a_verified_budget(self):
        self.module.apply_budget(self.policy, self.snapshot)
        self.host.write('etc/systemd/system.control/kubepods.slice.d/50-CPUQuota.conf', '[Slice]\nCPUQuota=100%\n')
        with self.assertRaisesRegex(ValueError, 'PERSISTED'):
            self.module.verify_budget(self.policy)

    def test_apply_waits_for_async_kubelet_memory_enforcement_without_restarting_again(self):
        self.host.delay_memory = 3
        with mock.patch('time.sleep'):
            result = self.module.apply_budget(self.policy, self.snapshot)
        self.assertTrue(result['hostVerified'])
        self.assertEqual(self.host.changes.count(['systemctl', 'restart', 'k3s-agent']), 1)
        self.assertEqual((self.root / 'sys/fs/cgroup/kubepods.slice/memory.max').read_text(), '3221225472')

    @unittest.skipUnless(sys.platform == 'linux', 'requires real POSIX flock')
    def test_real_node_lock_serializes_two_processes(self):
        code = """import importlib.util,pathlib,sys
s=importlib.util.spec_from_file_location('node_budget',sys.argv[1]);m=importlib.util.module_from_spec(s);s.loader.exec_module(m)
m.ROOT=pathlib.Path(sys.argv[2]);print('WAIT',flush=True)
with m._node_lock(): print('ACQUIRED',flush=True)
"""
        with self.real_lock():
            child = subprocess.Popen([sys.executable, '-I', '-c', code, str(HELPER), str(self.root)],
                                     stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True)
            self.addCleanup(lambda: child.kill() if child.poll() is None else None)
            self.assertEqual(child.stdout.readline().strip(), 'WAIT')
            self.assertIsNone(child.poll())
        out, err = child.communicate(timeout=10)
        self.assertEqual(child.returncode, 0, err)
        self.assertEqual(out.strip(), 'ACQUIRED')

    def test_snapshot_outside_owned_state_is_rejected(self):
        with self.assertRaises(ValueError):
            self.module.apply_budget(self.policy, self.root / 'outside')
        self.assertFalse(self.host.changes)


if __name__ == '__main__':
    unittest.main()
