import os
from pathlib import Path
import tempfile
from types import SimpleNamespace
import unittest
from unittest.mock import patch

import agy_setup


class AgySetupTest(unittest.TestCase):
    def test_inactive_backend_never_looks_for_or_requires_agy(self):
        manager = SimpleNamespace(directory=Path('/unused/dev'))
        with patch.object(agy_setup.shutil, 'which', side_effect=AssertionError('must not probe AGY')):
            for backend in ('codex', 'traex', 'doubao', 'deepseek', 'opencode'):
                agy_setup.validate_configuration(manager, {'agyBinary': '/missing/agy'}, {'backend': backend})

    def test_active_backend_uses_installed_binary_and_requires_explicit_native_auth(self):
        with tempfile.TemporaryDirectory() as directory:
            base = Path(directory).resolve()
            manager = SimpleNamespace(directory=base / 'env')
            binary = base / 'installed-agy'
            binary.write_text('#!/bin/sh\nexit 0\n')
            binary.chmod(0o700)
            settings = {'workspace': str(base / 'workspace'), 'agyBinary': str(binary)}
            config = {'backend': 'agy', 'sandboxMode': 'danger-full-access', 'agyAllowSharedAuth': True}
            agy_setup.validate_configuration(manager, settings, config)
            self.assertFalse((manager.directory / 'backend/agy').exists())
            for invalid in ({**config, 'agyAllowSharedAuth': False}, {**config, 'sandboxMode': 'read-only'}):
                with self.assertRaises(ValueError):
                    agy_setup.validate_configuration(manager, settings, invalid)
            with self.assertRaises(ValueError):
                agy_setup.validate_configuration(manager, {**settings, 'agyBinary': str(base / 'missing')}, config)

    def test_state_cannot_overlap_workspace_or_native_desktop_directory(self):
        with tempfile.TemporaryDirectory() as directory:
            base = Path(directory).resolve()
            manager = SimpleNamespace(directory=base / 'env')
            config = {'backend': 'agy', 'sandboxMode': 'danger-full-access', 'agyAllowSharedAuth': True}
            with patch.object(agy_setup.shutil, 'which', return_value='/installed/agy'):
                for home in (base / 'workspace', Path.home() / '.gemini'):
                    with self.assertRaises(ValueError):
                        agy_setup.validate_configuration(manager, {'workspace': str(base / 'workspace'), 'agyHome': str(home)}, config)

    def test_command_name_and_malformed_paths_have_consistent_validation(self):
        with tempfile.TemporaryDirectory() as directory:
            base = Path(directory).resolve()
            manager = SimpleNamespace(directory=base / 'env')
            config = {'backend': 'agy', 'sandboxMode': 'danger-full-access', 'agyAllowSharedAuth': True}
            settings = {'workspace': str(base / 'workspace'), 'agyBinary': 'agy'}
            with patch.object(agy_setup.shutil, 'which', return_value='/installed/agy'):
                agy_setup.validate_configuration(manager, settings, config)
                for key in ('agyBinary', 'agyHome'):
                    for value in (None, 123, True, [], {}, ''):
                        with self.assertRaises(ValueError):
                            agy_setup.validate_configuration(manager, {**settings, key: value}, config)


if __name__ == '__main__':
    unittest.main()
