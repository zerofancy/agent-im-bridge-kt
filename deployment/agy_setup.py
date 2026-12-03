"""Validate only the selected AGY backend; never download or bundle its executable."""

import os
from pathlib import Path
import shutil


def validate_configuration(manager, settings, config):
    if config.get('backend') != 'agy':
        return
    if config.get('sandboxMode', 'read-only') != 'danger-full-access':
        raise ValueError('AGY 仅支持 danger-full-access')
    if config.get('agyAllowSharedAuth') is not True:
        raise ValueError('AGY 沿用本机原生共享登录；请在本机显式设置 agyAllowSharedAuth=true')
    raw = settings.get('agyBinary', 'agy')
    if not isinstance(raw, str) or not raw.strip():
        raise ValueError('agyBinary 必须是已安装的 AGY 可执行文件')
    if ('/' in raw or '\\' in raw) and not Path(raw).is_absolute():
        raise ValueError('agyBinary 必须使用绝对路径')
    binary = shutil.which(raw, path=settings.get('path', os.environ.get('PATH', '')))
    if not binary:
        raise ValueError('未找到已安装的 agy；请先安装 AGY 或配置绝对 agyBinary，Bridge 不会下载它')
    home_value = settings.get('agyHome', str(manager.directory / 'backend/agy'))
    if not isinstance(home_value, str) or not home_value.strip():
        raise ValueError('agyHome 必须是绝对路径字符串')
    raw_home = Path(home_value)
    if not raw_home.is_absolute():
        raise ValueError('agyHome 必须使用绝对路径')
    home = raw_home.resolve()
    launch = (manager.directory / 'backend/agy-launch').resolve()
    from model_setup import MODEL_DIRECTORIES
    peers = [Path(settings['workspace']).resolve()] + [
        Path(settings.get(key, manager.directory / fallback)).resolve()
        for key, fallback in MODEL_DIRECTORIES if key != 'agyHome'
    ] + [(manager.directory / 'backend/deepseek-launch').resolve()]
    peers.append((Path.home() / '.gemini').resolve())
    def overlap(a, b):
        return a == b or a in b.parents or b in a.parents
    if overlap(home, launch) or any(overlap(p, home) or overlap(p, launch) for p in peers):
        raise ValueError('AGY 状态和启动目录必须独立于工作目录、其他后端与桌面 ~/.gemini')
