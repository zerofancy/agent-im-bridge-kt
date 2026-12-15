import importlib.util
import os
from pathlib import Path
import sys
import tempfile
from types import SimpleNamespace
import unittest
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parent))
import deploy_maintenance as dm
import deepseek_setup

spec = importlib.util.spec_from_file_location('bridge_manager', Path(__file__).with_name('bridgectl.py'))
b = importlib.util.module_from_spec(spec)
spec.loader.exec_module(b)


def _make_executable(path):
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text('#!/bin/sh\nexit 0\n', encoding='utf-8')
    path.chmod(0o755)


class StableExecutableTests(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)

    def test_preserves_homebrew_opt_symlink_without_resolving_to_cellar(self):
        prefix = self.root / 'homebrew'
        cellar_bin = prefix / 'Cellar/python@3.14/3.14.10/Frameworks/Python.framework/Versions/3.14/bin/python3.14'
        _make_executable(cellar_bin)
        opt_link = prefix / 'opt/python@3.14'
        opt_link.parent.mkdir(parents=True, exist_ok=True)
        opt_link.symlink_to(prefix / 'Cellar/python@3.14/3.14.10')
        opt_bin = prefix / 'opt/python@3.14/bin/python3.14'
        opt_bin.parent.mkdir(parents=True, exist_ok=True)
        opt_bin.symlink_to(cellar_bin)

        self.assertEqual(str(opt_bin), dm.stable_executable(opt_bin))

    def test_maps_stale_or_live_cellar_path_back_to_stable_opt_symlink(self):
        prefix = self.root / 'homebrew'
        new_bin = prefix / 'Cellar/python@3.14/3.14.10/Frameworks/Python.framework/Versions/3.14/bin/python3.14'
        _make_executable(new_bin)
        opt_bin = prefix / 'opt/python@3.14/bin/python3.14'
        opt_bin.parent.mkdir(parents=True, exist_ok=True)
        opt_bin.symlink_to(new_bin)

        stale_old_bin = prefix / 'Cellar/python@3.14/3.14.7/Frameworks/Python.framework/Versions/3.14/bin/python3.14'
        self.assertFalse(stale_old_bin.exists())
        self.assertEqual(str(opt_bin), dm.stable_executable(stale_old_bin))
        self.assertEqual(str(opt_bin), dm.stable_executable(new_bin))

    def test_node_path_keeps_homebrew_opt_symlink(self):
        prefix = self.root / 'homebrew'
        cellar_node = prefix / 'Cellar/node/24.9.0/bin/node'
        _make_executable(cellar_node)
        opt_node = prefix / 'opt/node/bin/node'
        opt_node.parent.mkdir(parents=True, exist_ok=True)
        opt_node.symlink_to(cellar_node)

        with patch.object(deepseek_setup.shutil, 'which', return_value=str(opt_node)):
            self.assertEqual(str(opt_node), deepseek_setup.node_path())

    def test_init_and_validate_and_args_use_stable_python_path(self):
        prefix = self.root / 'homebrew'
        cellar_py = prefix / 'Cellar/python@3.14/3.14.10/Frameworks/Python.framework/Versions/3.14/bin/python3.14'
        _make_executable(cellar_py)
        opt_py = prefix / 'opt/python@3.14/bin/python3.14'
        opt_py.parent.mkdir(parents=True, exist_ok=True)
        opt_py.symlink_to(cellar_py)

        mgr = b.Manager(self.root / 'bridge', 'dev')
        config = self.root / 'bot.json'
        b.atomic(config, {'appId': 'dev-bot'})
        with patch.object(b.sys, 'executable', str(opt_py)), \
                patch.object(b, 'run', return_value=SimpleNamespace(stderr='java version "25.0.2"', stdout='')):
            mgr.init(self.root / 'workspace', config, '/usr/bin/java')
        saved = b.read(mgr.directory / 'runtime.json')
        self.assertEqual(str(opt_py), saved['python'])

        # Legacy runtime.json pointing to deleted Cellar patch version heals in args() without mutating file.
        stale_py = str(prefix / 'Cellar/python@3.14/3.14.7/Frameworks/Python.framework/Versions/3.14/bin/python3.14')
        saved['python'] = stale_py
        b.atomic(mgr.directory / 'runtime.json', saved)
        before = (mgr.directory / 'runtime.json').read_bytes()
        with patch.object(b, 'run', return_value=SimpleNamespace(stderr='java version "25.0.2"', stdout='')):
            argv = mgr.args('r-demo', '_launch')
        self.assertEqual(str(opt_py), argv[0])
        self.assertEqual(before, (mgr.directory / 'runtime.json').read_bytes())

    def test_validate_rejects_missing_python_without_rewriting_runtime(self):
        mgr = b.Manager(self.root / 'bridge', 'dev')
        b.atomic(mgr.directory / 'config.json', {'appId': 'dev-bot'})
        runtime_path = mgr.directory / 'runtime.json'
        b.atomic(runtime_path, {
            'workspace': str(self.root / 'workspace'),
            'java': '/usr/bin/java',
            'python': str(self.root / 'no-such-python'),
        })
        original = runtime_path.read_bytes()
        with patch.object(b, 'run', return_value=SimpleNamespace(stderr='java version "25.0.2"', stdout='')):
            with self.assertRaisesRegex(ValueError, 'python'):
                mgr.validate()
        self.assertEqual(original, runtime_path.read_bytes())


class DeployServiceCleanupTests(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)
        self.m = b.Manager(self.root, 'dev')

    def test_launchd_list_and_remove_unlinks_plist_before_bootout(self):
        agents_dir = self.root / 'Library/LaunchAgents'
        agents_dir.mkdir(parents=True)
        disk_label = self.m.label + '.deploy.job-disk'
        mem_only_label = self.m.label + '.deploy.job-mem'
        other_label = 'top.ntutn.agent.bridge.other.dev.deploy.ignore'
        plist_path = agents_dir / (disk_label + '.plist')
        plist_path.write_bytes(b'plist')
        (agents_dir / (other_label + '.plist')).write_bytes(b'other')

        events = []

        def fake_run(argv, check=True, timeout=25):
            if argv[:2] == ['launchctl', 'list']:
                return SimpleNamespace(
                    returncode=0,
                    stdout=f'-\t0\t{disk_label}\n-\t0\t{mem_only_label}\n-\t0\t{other_label}\n',
                )
            if argv[:2] == ['launchctl', 'bootout']:
                events.append((argv, plist_path.exists()))
                return SimpleNamespace(returncode=0, stdout='', stderr='')
            raise AssertionError(f'Unexpected command: {argv}')

        found = dm.list_launchd_deploys(self.m.label, fake_run, agents_dir=agents_dir)
        self.assertEqual([disk_label, mem_only_label], found)

        dm.remove_launchd_deploy('gui/501', disk_label, fake_run, agents_dir=agents_dir)
        self.assertFalse(plist_path.exists())
        self.assertEqual([(['launchctl', 'bootout', f'gui/501/{disk_label}'], False)], events)

    def test_systemd_list_and_remove_respects_stop_flag(self):
        unit_dir = self.root / 'systemd-user'
        wants_dir = unit_dir / 'default.target.wants'
        wants_dir.mkdir(parents=True)
        label_a = self.m.label + '.deploy.job-a'
        label_b = self.m.label + '.deploy.job-b'
        (unit_dir / (label_a + '.service')).write_text('[Unit]\n', encoding='utf-8')
        (wants_dir / (label_b + '.service')).symlink_to(unit_dir / (label_b + '.service'))

        found = dm.list_systemd_deploys(unit_dir, self.m.label)
        self.assertEqual([label_a, label_b], found)

        calls = []
        fake_run = lambda argv, check=True, timeout=25: (calls.append(argv) or SimpleNamespace(returncode=0))
        dm.remove_systemd_deploy(unit_dir, label_a, fake_run, stop=False)
        self.assertFalse((unit_dir / (label_a + '.service')).exists())
        self.assertEqual([
            ['systemctl', '--user', 'disable', label_a + '.service'],
            ['systemctl', '--user', 'daemon-reload'],
        ], calls)

        calls.clear()
        dm.remove_systemd_deploy(unit_dir, label_b, fake_run, stop=True)
        self.assertFalse((wants_dir / (label_b + '.service')).is_symlink())
        self.assertEqual([
            ['systemctl', '--user', 'disable', label_b + '.service'],
            ['systemctl', '--user', 'daemon-reload'],
            ['systemctl', '--user', 'stop', label_b + '.service'],
        ], calls)

        # No-op when unit does not exist.
        calls.clear()
        dm.remove_systemd_deploy(unit_dir, self.m.label + '.deploy.missing', fake_run, stop=True)
        self.assertEqual([], calls)

    def test_prune_cleans_terminal_and_orphan_deploys_across_envs_but_keeps_active(self):
        prod = b.Manager(self.root, 'prod')
        dev_done = '00000000-0000-4000-8000-000000000011'
        dev_active = '00000000-0000-4000-8000-000000000012'
        prod_done = '00000000-0000-4000-8000-000000000021'
        prod_orphan = '00000000-0000-4000-8000-000000000022'
        b.atomic(self.m.job_path(dev_done), {'id': dev_done, 'state': 'succeeded', 'target': 'r-1'})
        b.atomic(self.m.job_path(dev_active), {'id': dev_active, 'state': 'draining', 'target': 'r-2'})
        b.atomic(prod.job_path(prod_done), {'id': prod_done, 'state': 'rolled-back', 'target': 'r-1'})

        registered = {
            self.m.label: [self.m.label + '.deploy.' + dev_done, self.m.label + '.deploy.' + dev_active],
            prod.label: [prod.label + '.deploy.' + prod_done, prod.label + '.deploy.' + prod_orphan],
        }
        removed_labels = []

        class FakeService(b.ServiceManager):
            def list_deploys(self, service_label):
                return list(registered.get(service_label, []))

            def remove_deploy(self, label, stop=True):
                removed_labels.append((label, stop))

        self.m.service = FakeService()
        removed_releases = self.m.prune()
        self.assertEqual([], removed_releases)
        self.assertEqual({
            (self.m.label + '.deploy.' + dev_done, True),
            (prod.label + '.deploy.' + prod_done, True),
            (prod.label + '.deploy.' + prod_orphan, True),
        }, set(removed_labels))

    def test_perform_cleans_other_deploys_first_and_self_after_terminal_state(self):
        old_id = '00000000-0000-4000-8000-000000000031'
        cur_id = '00000000-0000-4000-8000-000000000032'
        b.atomic(self.m.job_path(old_id), {'id': old_id, 'state': 'succeeded', 'target': 'old'})
        b.atomic(self.m.job_path(cur_id), {'id': cur_id, 'old': 'old', 'target': 'new', 'state': 'activating'})

        self.m.verify = lambda r: None
        self.m.validate = lambda: {}
        self.m.rpc = lambda action='status': {'pending': 0}
        self.m.wait_ready = lambda release: {}
        self.m.args = lambda *extra: ['worker']
        self.m.plist = self.root / 'job.plist'

        events = []

        class FakeService(b.ServiceManager):
            def list_deploys(self, service_label):
                if service_label == self_outer.m.label:
                    return [
                        self_outer.m.label + '.deploy.' + old_id,
                        self_outer.m.label + '.deploy.' + cur_id,
                    ]
                return []

            def remove_deploy(self, label, stop=True):
                events.append((label, stop, b.read(self_outer.m.job_path(cur_id))['state']))

        self_outer = self
        self.m.service = FakeService()
        self.m.perform(cur_id)

        self.assertEqual('succeeded', b.read(self.m.job_path(cur_id))['state'])
        # Old job cleaned up (with stop=True), current job cleaned up LAST (with stop=False) after reaching succeeded.
        self.assertEqual((self.m.label + '.deploy.' + cur_id, False, 'succeeded'), events[-1])
        self.assertIn((self.m.label + '.deploy.' + old_id, True, 'succeeded'), events[:-1])

    def test_perform_does_not_remove_self_when_activating_fails_and_retries(self):
        cur_id = '00000000-0000-4000-8000-000000000041'
        b.atomic(self.m.job_path(cur_id), {'id': cur_id, 'old': 'old', 'target': 'new', 'state': 'activating'})
        self.m.verify = lambda r: None
        self.m.validate = lambda: {}
        self.m.wait_ready = lambda release: {}
        self.m.rpc = lambda action='status': (_ for _ in ()).throw(RuntimeError('transient activate error'))

        removed = []

        class FakeService(b.ServiceManager):
            def remove_deploy(self, label, stop=True):
                removed.append(label)

        self.m.service = FakeService()
        with self.assertRaisesRegex(RuntimeError, 'transient activate error'):
            self.m.perform(cur_id)
        self.assertEqual('activating', b.read(self.m.job_path(cur_id))['state'])
        self.assertEqual([], removed)

    def test_submit_cleans_prior_terminal_deploys_and_cleans_self_on_load_failure(self):
        old_id = '00000000-0000-4000-8000-000000000051'
        b.atomic(self.m.job_path(old_id), {'id': old_id, 'state': 'cancelled', 'target': 'r-1'})
        self.m.verify = lambda r: None
        self.m.validate = lambda: {}
        self.m.args = lambda *extra: ['worker']

        removed = []

        class FailingService(b.ServiceManager):
            def list_deploys(self, service_label):
                return [self_outer.m.label + '.deploy.' + old_id]

            def load_deploy(self, label, argv, log):
                raise RuntimeError('bootstrap failed')

            def remove_deploy(self, label, stop=True):
                removed.append(label)

        self_outer = self
        self.m.service = FailingService()
        with self.assertRaisesRegex(RuntimeError, 'bootstrap failed'):
            self.m.submit('r-new')
        self.assertEqual(2, len(removed))
        self.assertEqual(self.m.label + '.deploy.' + old_id, removed[0])
        self.assertTrue(removed[1].startswith(self.m.label + '.deploy.'))


if __name__ == '__main__':
    unittest.main()
