"""The startup probe must report the same MCDR release the installer prepares."""
import hashlib
import json
from pathlib import Path

import pytest

from singleplayer_bridge import bootstrap


class _Probe:
    def __init__(self, version=None, returncode=0):
        self.returncode = returncode
        self.stdout = (version + '\n') if version else ''
        self.stderr = ''


def _probe(monkeypatch, version=None, returncode=0):
    monkeypatch.setattr(bootstrap.subprocess, 'run', lambda *a, **k: _Probe(version, returncode))


def _environment(common: Path) -> Path:
    if bootstrap.os.name == 'nt':
        python = common / 'runtime/.bridge-venv/Scripts/python.exe'
    else:
        python = common / 'runtime/.bridge-venv/bin/python'
    python.parent.mkdir(parents=True, exist_ok=True)
    python.write_bytes(b'')
    return python


def test_missing_environment_asks_for_the_download(tmp_path, monkeypatch):
    _probe(monkeypatch, version=bootstrap.MCDR_VERSION)
    assert bootstrap.install_state(tmp_path) == ('missing', 'the isolated environment is absent')


def test_corrupt_marker_is_logged_even_if_the_environment_is_missing(tmp_path, caplog):
    marker = tmp_path / 'runtime/runtime-install.json'
    marker.parent.mkdir()
    marker.touch()
    assert bootstrap.install_state(tmp_path)[0] == 'missing'
    assert 'Ignoring invalid runtime installation marker' in caplog.text


def test_installed_environment_reports_ready(tmp_path, monkeypatch):
    _probe(monkeypatch, version=bootstrap.MCDR_VERSION)
    _environment(tmp_path)
    bootstrap.write_json(tmp_path / 'runtime/runtime-install.json', dict(mcdr=bootstrap.MCDR_VERSION))
    assert bootstrap.install_state(tmp_path) == ('ready', f'MCDR {bootstrap.MCDR_VERSION} is installed')


def test_other_versions_are_reported_as_outdated(tmp_path, monkeypatch):
    _probe(monkeypatch, version='2.15.0')
    _environment(tmp_path)
    bootstrap.write_json(tmp_path / 'runtime/runtime-install.json', dict(mcdr=bootstrap.MCDR_VERSION))
    status, detail = bootstrap.install_state(tmp_path)
    assert status == 'outdated' and '2.15.0' in detail

    # A marker from an older bridge build is enough on its own.
    _probe(monkeypatch, version=bootstrap.MCDR_VERSION)
    bootstrap.write_json(tmp_path / 'runtime/runtime-install.json', dict(mcdr='2.15.0'))
    status, detail = bootstrap.install_state(tmp_path)
    assert status == 'outdated' and '2.15.0' in detail


def test_environment_that_cannot_import_mcdr_is_broken(tmp_path, monkeypatch):
    _environment(tmp_path)
    _probe(monkeypatch, returncode=1)
    assert bootstrap.install_state(tmp_path) == ('broken', 'the isolated environment cannot load MCDR')


def test_check_only_never_installs_and_reports_its_status(tmp_path, monkeypatch, capsys):
    _probe(monkeypatch, version=bootstrap.MCDR_VERSION)
    monkeypatch.setattr(bootstrap, 'install', lambda *a, **k: pytest.fail('check-only must not install'))
    monkeypatch.setattr('sys.argv', ['bootstrap.py', '--common', str(tmp_path), '--resources', str(tmp_path),
                                     '--check-only'])
    assert bootstrap.main() == 3
    assert json.loads(capsys.readouterr().out.strip())['status'] == 'missing'


@pytest.fixture(params=[
    b'', b'{"mcdr":', b'\xff', b'null', b'[]', b'"text"', b'{}', b'{"mcdr":42}',
    *(f'{{"mcdr":"{bootstrap.MCDR_VERSION}","checked_at":{value}}}'.encode() for value in
      ('null', 'true', '"yesterday"', '[]', '{}', '0', '-1', '1e999', 'NaN', '9999999999999')),
    f'{{"mcdr":"{bootstrap.MCDR_VERSION}","requirements_sha256":[]}}'.encode(),
])
def invalid_marker(tmp_path, request):
    _environment(tmp_path)
    marker = tmp_path / 'runtime/runtime-install.json'
    marker.write_bytes(request.param)
    return marker


def test_check_only_falls_back_to_outdated_for_invalid_marker(invalid_marker, tmp_path, monkeypatch, caplog, capsys):
    _probe(monkeypatch, version=bootstrap.MCDR_VERSION)
    monkeypatch.setattr(bootstrap, 'install', lambda *a, **k: pytest.fail('check-only must not install'))
    before = invalid_marker.read_bytes()
    monkeypatch.setattr('sys.argv', ['bootstrap.py', '--common', str(tmp_path), '--resources', str(tmp_path),
                                     '--check-only'])
    assert bootstrap.main() == 3
    assert json.loads(capsys.readouterr().out) == {
        'protocol': 1, 'status': 'outdated', 'expected_mcdr': bootstrap.MCDR_VERSION,
        'detail': 'the installation marker records no version',
    }
    assert invalid_marker.read_bytes() == before
    assert any('Ignoring invalid runtime installation marker' in r.message and 'runtime-install.json' in r.message
               for r in caplog.records if r.levelname == 'WARNING')


@pytest.fixture
def mock_install(tmp_path, monkeypatch):
    _environment(tmp_path)
    for name in ('config.yml', 'permission.yml'):
        (tmp_path / name).touch()
    # 安装接收独立的资源目录，不让布局迁移把测试资源当成旧共用文件。
    resources = tmp_path / 'runtime/test-resources'
    for name in ('runtime', 'bridge-plugin', 'adapter-plugin', 'chunk-adapter-plugin'):
        (resources / name).mkdir(parents=True)
    requirements = resources / 'requirements-prime-backup.txt'
    requirements.write_bytes(b'tested requirements')
    _probe(monkeypatch, version=bootstrap.MCDR_VERSION)
    dependency_calls = []
    monkeypatch.setattr(bootstrap, 'install_dependencies', lambda python, path, **k: dependency_calls.append(path))
    return resources, requirements, dependency_calls


def test_install_repairs_invalid_marker(invalid_marker, tmp_path, mock_install, caplog):
    resources, requirements, dependency_calls = mock_install
    python = bootstrap.install(tmp_path, resources)
    assert dependency_calls == [requirements]
    marker = json.loads(invalid_marker.read_bytes())
    assert marker['mcdr'] == bootstrap.MCDR_VERSION
    assert marker['requirements_sha256'] == hashlib.sha256(requirements.read_bytes()).hexdigest()
    assert 0 < marker['checked_at'] <= bootstrap.time.time()
    assert marker['python'] == str(python)
    assert any('Ignoring invalid runtime installation marker' in r.message and 'runtime-install.json' in r.message
               for r in caplog.records if r.levelname == 'WARNING')
    assert bootstrap.install_state(tmp_path)[0] == 'ready'
    bootstrap.install(tmp_path, resources)
    assert dependency_calls == [requirements]


def test_bad_checked_at_for_matching_requirements_still_checks_dependencies(tmp_path, mock_install, caplog):
    resources, requirements, dependency_calls = mock_install
    marker = tmp_path / 'runtime/runtime-install.json'
    bootstrap.write_json(marker, dict(mcdr=bootstrap.MCDR_VERSION, checked_at=True,
        requirements_sha256=hashlib.sha256(requirements.read_bytes()).hexdigest()))
    bootstrap.install(tmp_path, resources)
    assert dependency_calls == [requirements]
    assert 'invalid checked_at' in caplog.text


def test_an_expected_version_mismatch_stops_before_installing(tmp_path, monkeypatch):
    monkeypatch.setattr(bootstrap, 'install', lambda *a, **k: pytest.fail('a mismatched bundle must not install'))
    monkeypatch.setattr('sys.argv', ['bootstrap.py', '--common', str(tmp_path), '--resources', str(tmp_path),
                                     '--expected-mcdr', '0.0.1'])
    assert bootstrap.main() == 3
