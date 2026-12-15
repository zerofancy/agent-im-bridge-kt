"""Deployment maintenance helpers: stable executable paths and terminal deploy cleanup."""

import hashlib
import os
from pathlib import Path
import re

from state_files import read

_HOMEBREW_CELLAR_RE = re.compile(r'^(?P<prefix>.+)/Cellar/(?P<formula>[^/]+)/[^/]+/.+/(?P<name>[^/]+)$')


def stable_executable(path):
    """Return an absolute executable path without pinning Homebrew Cellar patch versions."""
    if not path:
        return ''
    expanded = os.path.abspath(os.path.expanduser(str(path)))
    match = _HOMEBREW_CELLAR_RE.match(expanded)
    if not match:
        return expanded
    prefix = Path(match.group('prefix'))
    formula = match.group('formula')
    name = match.group('name')
    candidates = (
        prefix / 'opt' / formula / 'bin' / name,
        prefix / 'opt' / formula / 'libexec' / 'bin' / name,
        prefix / 'bin' / name,
    )
    for candidate in candidates:
        if candidate.is_file() and (os.name == 'nt' or os.access(candidate, os.X_OK)):
            return str(candidate)
    return expanded


def validate_python(settings):
    """Validate configured python path when present, resolving stale Homebrew Cellar links."""
    if 'python' not in settings:
        return None
    raw = settings.get('python')
    if not isinstance(raw, str) or not raw.strip():
        raise ValueError('runtime.json 的 python 路径无效；请更新为有效的 Python 绝对路径')
    resolved = stable_executable(raw)
    target = Path(resolved)
    if not target.is_file() or (os.name != 'nt' and not os.access(target, os.X_OK)):
        raise ValueError(
            'runtime.json 的 python 路径不存在或不可执行：'
            + raw
            + '；请更新为有效的 Python 绝对路径'
        )
    return resolved


def env_service_label(root, env):
    return 'top.ntutn.agent.bridge.' + hashlib.sha256(str(root).encode()).hexdigest()[:12] + '.' + env


def list_launchd_deploys(service_label, run_fn, agents_dir=None):
    directory = agents_dir or (Path.home() / 'Library/LaunchAgents')
    prefix = service_label + '.deploy.'
    labels = set()
    if directory.is_dir():
        for plist in directory.glob(prefix + '*.plist'):
            labels.add(plist.stem)
    try:
        result = run_fn(['launchctl', 'list'], check=False)
    except OSError:
        result = None
    if result is not None and getattr(result, 'returncode', 1) == 0:
        for line in (getattr(result, 'stdout', '') or '').splitlines():
            parts = line.split('\t')
            if len(parts) >= 3 and parts[2].startswith(prefix):
                labels.add(parts[2])
    return sorted(labels)


def remove_launchd_deploy(domain, label, run_fn, agents_dir=None):
    directory = agents_dir or (Path.home() / 'Library/LaunchAgents')
    (directory / (label + '.plist')).unlink(missing_ok=True)
    run_fn(['launchctl', 'bootout', domain + '/' + label], check=False)


def list_systemd_deploys(unit_dir, service_label):
    prefix = service_label + '.deploy.'
    labels = set()
    for base in (unit_dir, unit_dir / 'default.target.wants'):
        if base.is_dir():
            for unit in base.glob(prefix + '*.service'):
                labels.add(unit.name[:-len('.service')])
    return sorted(labels)


def remove_systemd_deploy(unit_dir, label, run_fn, stop=True):
    unit = label + '.service'
    unit_path = unit_dir / unit
    wants_path = unit_dir / 'default.target.wants' / unit
    existed = unit_path.exists() or unit_path.is_symlink() or wants_path.exists() or wants_path.is_symlink()
    if not existed:
        return
    run_fn(['systemctl', '--user', 'disable', unit], check=False)
    unit_path.unlink(missing_ok=True)
    wants_path.unlink(missing_ok=True)
    run_fn(['systemctl', '--user', 'daemon-reload'], check=False)
    if stop:
        run_fn(['systemctl', '--user', 'stop', unit], check=False)


def cleanup_terminal_deploys(manager, terminal_states, all_envs=False, exclude_job_id=None):
    """Unload and remove terminal or orphaned deploy executors without touching active jobs."""
    envs = ('prod', 'dev') if all_envs else (manager.env,)
    removed = []
    for env in envs:
        env_label = manager.label if env == manager.env else env_service_label(manager.root, env)
        prefix = env_label + '.deploy.'
        jobs_dir = manager.root / 'deployment' / env / 'jobs'
        for deploy_label in manager.service.list_deploys(env_label):
            if not deploy_label.startswith(prefix):
                continue
            job_id = deploy_label[len(prefix):]
            if exclude_job_id and env == manager.env and job_id == exclude_job_id:
                continue
            job = read(jobs_dir / (job_id + '.json'))
            if job and job.get('state') not in terminal_states:
                continue
            manager.service.remove_deploy(deploy_label)
            removed.append(deploy_label)
    return removed
