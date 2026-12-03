"""Install the tested MCDR/PB runtime without modifying global Python packages."""
from singleplayer_bridge.i18n import tr
import argparse
import hashlib
import json
import logging
import os
import shutil
import subprocess
import sys
import time
import urllib.request
import venv
import zipfile
from pathlib import Path

from .profiles import read_json, write_json
from .installation_progress import InstallationProgress
from . import __version__

PRIME_VERSION = '1.13.1'
PRIME_HASH = '081c91872ff3f6ab438328b96237e5e8db87ebff28e46b909eca804b6320db2b'
PRIME_URL = 'https://github.com/TISUnion/PrimeBackup/releases/download/v1.13.1/PrimeBackup-v1.13.1.pyz'
# The MCDR release this bridge is adapted to; the mod passes the same value before installing.
MCDR_VERSION = '2.16.0'
PIP_INDEXES = ['https://pypi.org/simple', 'https://pypi.tuna.tsinghua.edu.cn/simple',
               'https://mirrors.aliyun.com/pypi/simple/', 'https://mirrors.ustc.edu.cn/pypi/simple',
               'https://repo.huaweicloud.com/repository/pypi/simple']
# 代理仅用于带固定 SHA-256 的 GitHub 发行文件。
DEFAULT_MIRRORS = ['https://gh-proxy.com/', 'https://ghfast.top/']


def _read_runtime_marker(path):
    try:
        marker = read_json(path)
    except FileNotFoundError:
        return {}
    except (OSError, ValueError, RecursionError) as exc:
        logging.warning('Ignoring invalid runtime installation marker %s (%s)', path, type(exc).__name__)
        return {}
    if not isinstance(marker, dict):
        logging.warning('Ignoring invalid runtime installation marker %s (expected a JSON object)', path)
        return {}
    if not isinstance(marker.get('mcdr'), str) or not marker['mcdr'].strip():
        logging.warning('Ignoring invalid runtime installation marker %s (invalid mcdr)', path)
        return {}
    # 旧标记可以只记录版本；缺少时间戳或依赖哈希时，正常安装会重新检查依赖。
    if 'checked_at' in marker:
        checked_at = marker['checked_at']
        if type(checked_at) not in (int, float) or not 0 < checked_at <= time.time():
            logging.warning('Ignoring invalid runtime installation marker %s (invalid checked_at)', path)
            return {}
    if 'requirements_sha256' in marker:
        signature = marker['requirements_sha256']
        if not isinstance(signature, str) or len(signature) != 64 or any(c not in '0123456789abcdef' for c in signature):
            logging.warning('Ignoring invalid runtime installation marker %s (invalid requirements_sha256)', path)
            return {}
    return marker


def download_checked(urls, destination, digest, opener=urllib.request.urlopen):
    destination = Path(destination)
    temporary = destination.with_name(destination.name + '.download')
    for url in urls:
        try:
            started = time.monotonic()
            request = urllib.request.Request(url, headers={'User-Agent': f'MCDR-Singleplayer-Bridge/{__version__}'})
            with opener(request, timeout=15) as response, temporary.open('wb') as output:
                total = 0
                while chunk := response.read(65536):
                    total += len(chunk)
                    if total > 50 * 1024 * 1024 or time.monotonic() - started > 90:
                        raise OSError('Download too large or too slow')
                    output.write(chunk)
            if hashlib.sha256(temporary.read_bytes()).hexdigest() != digest:
                raise ValueError(tr('error.downloaded_artifact_hash_does_not_match_the_tested_release'))
            temporary.replace(destination)
            logging.info('Verified download succeeded: %s', url)
            return
        except Exception as exc:
            logging.warning('Download failed, trying next source: %s (%s)', url, type(exc).__name__)
            temporary.unlink(missing_ok=True)
    raise RuntimeError(tr('error.all_download_sources_failed_see_log_install_log'))


def install_dependencies(python, requirements, indexes=None, runner=subprocess.run, progress=None):
    for attempt, index in enumerate(indexes or PIP_INDEXES, 1):
        if progress:
            progress('dependencies', attempt)
        logging.info('Installing/updating tested runtime packages using %s', index)
        try:
            result = runner([str(python), '-m', 'pip', 'install', '--upgrade', '--disable-pip-version-check',
                '--timeout', '15', '--retries', '1', '--index-url', index, '-r', str(requirements)],
                stdout=sys.stdout, stderr=sys.stderr, timeout=600,
                creationflags=getattr(subprocess, 'CREATE_NO_WINDOW', 0))
        except subprocess.TimeoutExpired:
            continue
        if result.returncode == 0:
            return
    raise RuntimeError(tr('error.dependency_installation_failed_on_all_indexes'))


def pack(source, target):
    with zipfile.ZipFile(target, 'w', zipfile.ZIP_DEFLATED) as archive:
        for file in source.rglob('*'):
            if file.is_file() and '__pycache__' not in file.parts and file.suffix != '.pyc' and file.name != '.gitignore':
                entry = zipfile.ZipInfo(file.relative_to(source).as_posix())
                entry.compress_type = zipfile.ZIP_DEFLATED
                archive.writestr(entry, file.read_bytes())


def configure_common(common, python, runtime):
    """Shared config/permissions/plugins; cwd is chosen by the controller per world."""
    from ruamel.yaml import YAML
    yaml = YAML()
    config_dir = common
    config_dir.mkdir(parents=True, exist_ok=True)
    path = config_dir / 'config.yml'
    config = yaml.load(path.read_text(encoding='utf-8-sig'))
    desired = dict(working_directory='.', start_command=[str(python), str(runtime / 'bridge_proxy.py'), '--config-env'],
                   plugin_directories=[str(config_dir / 'plugins')], encoding='utf8', decoding='utf8', advanced_console=False)
    if any(config.get(key) != value for key, value in desired.items()):
        config.update(desired)
        config.setdefault('rcon', {})['enable'] = False
        with path.open('w', encoding='utf8') as output:
            yaml.dump(config, output)


def install(common, resources, update=False, progress=None, controller_locked=False):
    progress = progress or (lambda stage, attempt=0: None)
    common, resources = Path(common).resolve(), Path(resources).resolve()
    common.mkdir(parents=True, exist_ok=True)
    from .layout import migrate_legacy
    migrate_legacy(common, controller_locked=controller_locked)
    runtime_root = common / 'runtime'
    config_dir = common
    environment = runtime_root / '.bridge-venv'
    python = environment / ('Scripts/python.exe' if os.name == 'nt' else 'bin/python')
    progress('environment')
    if not python.exists():
        venv.EnvBuilder(with_pip=True).create(environment)
    marker = runtime_root / 'runtime-install.json'
    requirements = resources / 'requirements-prime-backup.txt'
    signature = hashlib.sha256(requirements.read_bytes()).hexdigest()
    previous = _read_runtime_marker(marker)
    probe = subprocess.run([str(python), '-c',
        "import apscheduler, sqlalchemy, blake3, mcdreforged, pathspec, psutil, pydantic, pytz, typing_extensions, xxhash, zstandard; "
        "from importlib.metadata import version; assert version('mcdreforged') == '" + MCDR_VERSION + "'"],
        capture_output=True, timeout=30, creationflags=getattr(subprocess, 'CREATE_NO_WINDOW', 0))
    if update or probe.returncode != 0 or previous.get('requirements_sha256') != signature or time.time() - previous.get('checked_at', 0) > 86400:
        install_dependencies(python, requirements, progress=progress)
    progress('files')
    runtime = runtime_root / 'bridge-runtime'
    shutil.copytree(resources / 'runtime', runtime, dirs_exist_ok=True, ignore=shutil.ignore_patterns('__pycache__', '*.pyc'))
    plugins = config_dir / 'plugins'
    plugins.mkdir(exist_ok=True)
    progress('config')
    # MCDR init refuses existing directories; generate defaults separately then copy missing shared files.
    if not (config_dir / 'config.yml').exists() or not (config_dir / 'permission.yml').exists():
        import tempfile
        with tempfile.TemporaryDirectory(prefix='.mcdr-init-', dir=runtime_root) as directory:
            subprocess.run([str(python), '-m', 'mcdreforged', 'init'], cwd=directory, check=True,
                           creationflags=getattr(subprocess, 'CREATE_NO_WINDOW', 0))
            for name in ('config.yml', 'permission.yml'):
                if not (config_dir / name).exists():
                    shutil.copy2(Path(directory) / name, config_dir / name)
    configure = [str(python), str(resources / 'bridge_bootstrap.py'), '--configure-only', '--common', str(common), '--resources', str(resources)]
    subprocess.run(configure, check=True, creationflags=getattr(subprocess, 'CREATE_NO_WINDOW', 0))
    progress('plugins')
    # Backup plugins are opt-in. Keep bundled adapters outside the live plugin directory
    # until their upstream plugin is present; first-run chat provides install buttons.
    from .plugin_archives import archives
    bundled_plugins = [('bridge-plugin', 'singleplayer_bridge.mcdr')]
    adapter_store = runtime_root / 'backup-adapters'
    adapter_store.mkdir(exist_ok=True)
    for folder, plugin_id, upstream in [('adapter-plugin', 'singleplayer_prime_backup', 'prime_backup'),
                                        ('chunk-adapter-plugin', 'singleplayer_chunk_backup', 'chunk_backup')]:
        pack(resources / folder, adapter_store / (plugin_id + '.mcdr'))
        tested = '1.13.1' if upstream == 'prime_backup' else '2.0.3'
        existing = archives(common, upstream)
        if len(existing) == 1 and existing[0][1] == tested:
            bundled_plugins.append((folder, plugin_id + '.mcdr'))
    for folder, name in bundled_plugins:
        plugin_id = name.removesuffix('.mcdr')
        prepared = runtime_root / (name + '.prepared')
        pack(resources / folder, prepared)
        target = plugins / name
        if target.exists() and target.read_bytes() == prepared.read_bytes():
            prepared.unlink()
            continue
        for file, _ in archives(common, plugin_id):
            history = runtime_root / 'install-history' / str(time.time_ns())
            history.mkdir(parents=True, exist_ok=True)
            shutil.move(str(file), str(history / file.name))
        prepared.replace(target)
    write_json(marker, dict(mcdr=MCDR_VERSION, backup_plugins_opt_in=True, requirements_sha256=signature, checked_at=time.time(), python=str(python)))
    return python


def install_state(common, expected=MCDR_VERSION):
    """Report whether the shared runtime already offers the adapted MCDR release."""
    runtime_root = Path(common).resolve() / 'runtime'
    marker = _read_runtime_marker(runtime_root / 'runtime-install.json')
    environment = runtime_root / '.bridge-venv'
    python = environment / ('Scripts/python.exe' if os.name == 'nt' else 'bin/python')
    if not python.exists():
        return 'missing', 'the isolated environment is absent'
    probe = subprocess.run([str(python), '-c', "import importlib.metadata as m; print(m.version('mcdreforged'))"],
                           capture_output=True, text=True, timeout=30,
                           creationflags=getattr(subprocess, 'CREATE_NO_WINDOW', 0))
    if probe.returncode != 0:
        return 'broken', 'the isolated environment cannot load MCDR'
    installed = (probe.stdout or '').strip().splitlines()
    version = installed[-1] if installed else ''
    # An older marker records an installation that predates this bridge build.
    if marker.get('mcdr') != expected:
        return 'outdated', f"the installation marker records {marker.get('mcdr') or 'no version'}"
    if version != expected:
        return 'outdated', f"the environment provides MCDR {version or 'nothing'}"
    return 'ready', f'MCDR {version} is installed'


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--common', required=True, type=Path)
    parser.add_argument('--resources', required=True, type=Path)
    parser.add_argument('--update', action='store_true')
    parser.add_argument('--check-only', action='store_true')
    parser.add_argument('--expected-mcdr', default=MCDR_VERSION)
    parser.add_argument('--configure-only', action='store_true')
    parser.add_argument('--config', type=Path)
    parser.add_argument('--state', type=Path)
    parser.add_argument('--client-id')
    parser.add_argument('--parent-pid')
    args = parser.parse_args()
    args.common.mkdir(parents=True, exist_ok=True)
    log_dir = args.common / 'log'
    log_dir.mkdir(parents=True, exist_ok=True)
    (args.common / 'runtime').mkdir(exist_ok=True)
    logging.basicConfig(filename=log_dir / 'install.log', level=logging.INFO,
                        format='%(asctime)s %(levelname)s %(message)s', encoding='utf8')
    if args.configure_only:
        configure_common(args.common.resolve(), Path(sys.executable), args.common.resolve() / 'runtime/bridge-runtime')
        return 0
    if args.expected_mcdr != MCDR_VERSION:
        logging.error('The bridge bundle expects MCDR %s but this installer adapts %s', args.expected_mcdr, MCDR_VERSION)
        return 3
    if args.check_only:
        status, detail = install_state(args.common, args.expected_mcdr)
        logging.info('Runtime check: %s (%s)', status, detail)
        print(json.dumps(dict(protocol=1, status=status, expected_mcdr=args.expected_mcdr, detail=detail)))
        return 0 if status == 'ready' else 3
    progress = InstallationProgress(args.common, args.client_id)
    try:
        from .supervisor import lock_common
        try:
            installation_lock = lock_common(args.common, '.installation.lock')
        except OSError:
            progress.report('waiting_instance')
            return 2
        try:
            try:
                active_controller_lock = lock_common(args.common)
            except OSError:
                progress.report('waiting_instance')
                return 2
            try:
                progress.report('preparing')
                python = install(args.common, args.resources, args.update, progress=progress.report, controller_locked=True)
            finally:
                active_controller_lock.close()
        finally:
            installation_lock.close()
        if args.state:
            progress.report('starting')
            process = subprocess.Popen([str(python), str(args.common / 'runtime/bridge-runtime/bridge_supervisor.py'),
                '--common', str(args.common), '--config', str(args.config), '--state', str(args.state),
                '--client-id', args.client_id, '--parent-pid', args.parent_pid],
                creationflags=getattr(subprocess, 'CREATE_NO_WINDOW', 0))
            return process.wait()
        return 0
    except Exception:
        progress.report('failed')
        logging.exception('Automatic installation failed')
        return 1


if __name__ == '__main__':
    raise SystemExit(main())
