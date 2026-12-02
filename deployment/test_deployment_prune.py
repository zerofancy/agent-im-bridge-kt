import importlib.util
import os
from pathlib import Path
import sys
import tempfile
import unittest
from unittest.mock import patch

spec = importlib.util.spec_from_file_location('bridge_manager', Path(__file__).with_name('bridgectl.py'))
b = importlib.util.module_from_spec(spec); spec.loader.exec_module(b)


class DeploymentPruneTests(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory(); self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name); self.m = b.Manager(self.root)
        self.dist = self.root / 'dist'
        (self.dist / 'lib').mkdir(parents=True)
        (self.dist / 'lib/agent-im-bridge-kt.jar').write_bytes(b'old jar')
        (self.dist / 'libexec').mkdir(); (self.dist / 'libexec/bridgectl.py').write_text('manager')

    def publish_with_mtime(self, content, mtime):
        (self.dist / 'lib/agent-im-bridge-kt.jar').write_bytes(content)
        name = self.m.publish(self.dist)
        os.utime(self.m.release(name), (mtime, mtime))
        return name

    def activate_fake_job(self):
        job = {'id': '00000000-0000-4000-8000-000000000001', 'old': 'old',
               'target': 'new', 'state': 'activating'}
        b.atomic(self.m.job_path(job['id']), job)
        self.m.verify = lambda r: None
        self.m.validate = lambda: {}
        self.m.rpc = lambda action='status': {'pending': 0}
        self.m.wait_ready = lambda release: {}
        self.m.args = lambda *extra: ['worker']
        self.m.plist = self.root / 'job.plist'
        return job

    def test_prune_age_filter_keeps_recent_and_latest_three_releases(self):
        now = b.time.time()
        hour = 3600; day = 86400
        new1 = self.publish_with_mtime(b'new-1', now - hour)
        new2 = self.publish_with_mtime(b'new-2', now - 2 * hour)
        old1 = self.publish_with_mtime(b'old-1', now - 10 * day)
        old2 = self.publish_with_mtime(b'old-2', now - 11 * day)
        removed = self.m.prune(older_than_days=3)
        self.assertEqual([old2], removed)
        for kept in (new1, new2, old1):
            self.assertTrue(self.m.verify(kept).exists())

    def test_auto_prune_is_best_effort_and_swallows_cleanup_failures(self):
        with patch.object(self.m, 'prune', side_effect=RuntimeError('stale cleanup failed')):
            self.m.auto_prune()

    def test_successful_perform_runs_auto_prune_after_activation(self):
        job = self.activate_fake_job()
        with patch.object(self.m, 'auto_prune') as auto_prune:
            self.m.perform(job['id'])
        self.assertEqual('succeeded', b.read(self.m.job_path(job['id']))['state'])
        auto_prune.assert_called_once_with()


if __name__ == '__main__':
    unittest.main()
