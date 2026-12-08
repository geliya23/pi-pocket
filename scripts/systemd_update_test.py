#!/usr/bin/env python3
"""Privileged disposable GitHub-runner acceptance: real systemd signed upgrade + rollback.
NEVER run on a host with an existing /opt/pi-pocket or pi-pocket.service.
"""
import argparse
import hashlib
import io
import json
import os
import pathlib
import shutil
import subprocess
import tarfile
import tempfile
import time
import urllib.request


def run(*args):
    return subprocess.run(args, check=True, stdout=subprocess.PIPE, stderr=subprocess.PIPE).stdout.decode()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--old', type=pathlib.Path, required=True)
    parser.add_argument('--new', type=pathlib.Path, required=True)
    parser.add_argument('--fixture', type=pathlib.Path, required=True)
    args = parser.parse_args()
    version = run(str(args.new.resolve()), '--version').strip().removeprefix('pi-pocket-server ')
    major, minor, patch = map(int, version.split('.'))
    broken_version = f'{major}.{minor}.{patch + 1}'
    if os.geteuid() != 0:
        raise SystemExit('Requires sudo on a DISPOSABLE GitHub runner')
    if pathlib.Path('/opt/pi-pocket').exists() or pathlib.Path('/etc/systemd/system/pi-pocket.service').exists():
        raise SystemExit('Refusing to modify existing Pi Pocket installation')
    root = pathlib.Path('/opt/pi-pocket')
    created_units = []
    with tempfile.TemporaryDirectory(prefix='pi-pocket-acceptance-') as temp:
        temp = pathlib.Path(temp)
        try:
            releases = root / 'releases'
            (releases / '0.0.9').mkdir(parents=True)
            shutil.copy2(args.old, releases / '0.0.9/pi-pocket-server')
            (root / 'current').symlink_to(releases / '0.0.9')
            run('openssl', 'ecparam', '-name', 'prime256v1', '-genkey', '-noout', '-out', str(temp / 'test-private.pem'))
            run('openssl', 'pkey', '-in', str(temp / 'test-private.pem'), '-pubout', '-out', str(temp / 'test-public.pem'))
            (temp / 'token').write_text('c' * 48)
            (temp / 'admin').write_text('a' * 48)
            config = dict(bind='127.0.0.1:18789', piCommand=str(args.fixture.resolve()), tokenFile=str(temp / 'token'), adminTokenFile=str(temp / 'admin'), stateDir=str(temp / 'state'), projects=[dict(id='test', name='Disposable acceptance', path=str(temp))], idleTimeoutSeconds=2, updatePublicKeyFile=str(temp / 'test-public.pem'))
            config_path = temp / 'config.json'
            config_path.write_text(json.dumps(config))
            base_unit = '[Unit]\nAfter=network.target\n[Service]\nType={kind}\nExecStart=/opt/pi-pocket/current/pi-pocket-server {command} --config {config}\nTimeoutStartSec=infinity\nTimeoutStopSec=infinity\nKillMode=process\nUMask=0077\n'
            for name, kind, command in [('pi-pocket.service', 'simple', 'serve'), ('pi-pocket-update.service', 'oneshot', 'update execute')]:
                unit = pathlib.Path('/etc/systemd/system') / name
                unit.write_text(base_unit.format(kind=kind, command=command, config=config_path))
                created_units.append(unit)
            run('systemctl', 'daemon-reload')
            run('systemctl', 'start', 'pi-pocket.service')

            def api(path, body=None, admin=False):
                req = urllib.request.Request('http://127.0.0.1:18789/api/v1/' + path, data=json.dumps(body).encode() if body is not None else None, headers={'Authorization': 'Bearer ' + ('a' if admin else 'c') * 48, 'Content-Type': 'application/json'})
                with urllib.request.urlopen(req, timeout=10) as response:
                    return json.load(response)

            for _ in range(100):
                try:
                    if api('info')['serverVersion'] == '0.0.9':
                        break
                except Exception:
                    time.sleep(.1)
            else:
                raise RuntimeError('old service not healthy')

            def stage(version, binary):
                directory = temp / 'state/updates'
                payload = binary.read_bytes()
                archive = directory / 'artifact.tar.gz'
                with tarfile.open(archive, 'w:gz') as tar:
                    entry = tarfile.TarInfo('pi-pocket-server')
                    entry.mode = 0o755
                    entry.size = len(payload)
                    tar.addfile(entry, io.BytesIO(payload))
                name = f'pi-pocket-server-{version}-linux-x86_64-musl.tar.gz'
                manifest = dict(schemaVersion=1, channel='stable', repository='geliya23/pi-pocket', version=version, protocolVersion=1, minServerVersion='0.0.9', minPiVersion='1.8.0', assets=[dict(kind='linux-server', platform='linux-x86_64-musl', name=name, url=f'https://github.com/geliya23/pi-pocket/releases/download/v{version}/{name}', size=archive.stat().st_size, sha256=hashlib.sha256(archive.read_bytes()).hexdigest())])
                (directory / 'manifest.json').write_text(json.dumps(manifest, separators=(',', ':')))
                run('openssl', 'dgst', '-sha256', '-sign', str(temp / 'test-private.pem'), '-out', str(directory / 'manifest.sig'), str(directory / 'manifest.json'))
                (directory / 'state.json').write_text(json.dumps(dict(state='downloaded', targetVersion=version, updatedAt='2026-01-01T00:00:00Z')))

            def await_state(expected, seconds=100):
                end = time.monotonic() + seconds
                while time.monotonic() < end:
                    try:
                        state = api('updates/status', admin=True)
                        if state['state'] == expected:
                            return state
                        if state['state'] == 'failed':
                            raise RuntimeError('updater entered failed state')
                    except (OSError, ValueError):
                        pass
                    time.sleep(.25)
                raise RuntimeError('timed out waiting for ' + expected)

            stage(version, args.new)
            api('updates/apply', dict(version=version, confirm=True), admin=True)
            await_state('healthy')
            assert api('info')['serverVersion'] == version
            assert (root / 'current').resolve() == releases / version
            # Terminal HTTP state can precede oneshot cleanup/process exit.
            for _ in range(100):
                if run('systemctl', 'show', '--property=ActiveState', '--value', 'pi-pocket-update.service').strip() == 'inactive':
                    assert run('systemctl', 'show', '--property=ExecMainStatus', '--value', 'pi-pocket-update.service').strip() == '0'
                    break
                time.sleep(.1)
            else:
                raise RuntimeError('successful updater did not exit cleanly')
            print(f'PASS signed upgrade 0.0.9 -> {version}, real systemd restart + Pi startup probe', flush=True)
            # A signed fixture passes --version but deliberately cannot serve. Test key only.
            broken = temp / 'broken-server'
            broken.write_text(f'#!/bin/sh\nif [ "$1" = --version ]; then echo "pi-pocket-server {broken_version}"; exit 0; fi\nexit 1\n')
            broken.chmod(0o755)
            stage(broken_version, broken)
            api('updates/apply', dict(version=broken_version, confirm=True), admin=True)
            await_state('rolledBack', seconds=120)
            assert api('info')['serverVersion'] == version
            assert (root / 'current').resolve() == releases / version
            print(f'PASS unhealthy signed {broken_version} fixture rolled back to healthy {version}', flush=True)
        except Exception:
            for unit in ['pi-pocket.service', 'pi-pocket-update.service']:
                print(run('journalctl', '-u', unit, '--no-pager', '-n', '50'))
            raise
        finally:
            subprocess.run(['systemctl', 'stop', 'pi-pocket-update.service', 'pi-pocket.service'], timeout=30)
            for unit in created_units:
                if unit.parent == pathlib.Path('/etc/systemd/system'):
                    unit.unlink(missing_ok=True)
            run('systemctl', 'daemon-reload')
            if root == pathlib.Path('/opt/pi-pocket') and root.exists():
                shutil.rmtree(root)


if __name__ == '__main__':
    main()
