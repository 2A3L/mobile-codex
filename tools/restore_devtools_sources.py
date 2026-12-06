#!/usr/bin/env python3
"""Recover a verified source bundle or its pinned base source archives.

Never executes or extracts downloaded code. Used only after normal collection fails.
"""
from __future__ import annotations
import argparse
import hashlib
import json
from pathlib import Path
import re
import shutil
import urllib.request
import zipfile

ROOT = Path(__file__).resolve().parents[1]
URL = 'https://github.com/nokryong/mobile-codex/releases/download/v0.3.9/devtools-corresponding-source.zip'
SHA256 = '8308a21dda8dfdb8ca176137ebe29a4beefc94cbc3625b0cd081d264af772f95'
SIZE = 1163126230


def records_for(lock, ssh_lock=None):
    records = [('termux-build-recipes', lock['recipeArchive'])]
    packages = lock['packages']
    if ssh_lock is not None:
        records.append(('termux-ssh-build-recipes', ssh_lock['recipeArchive']))
        packages = packages + ssh_lock['packages']
    for package in packages:
        if package.get('recipeArchive'):
            records.append((package['name'] + '-build-recipes', package['recipeArchive']))
        sources = package.get('sources')
        if sources is None:
            sources = ([{'url': package['sourceArchive'], 'sha256': package['sourceSha256']}]
                       if package.get('sourceArchive') else [])
        records.extend((f"{package['name']}-{i}", source) for i, source in enumerate(sources))
    result = []
    for name, record in records:
        if not re.fullmatch(r'[0-9a-f]{64}', record['sha256']) or not record['url'].startswith('https://'):
            raise ValueError('Invalid pinned source record')
        result.append({'name': name, **record, 'archive': 'archives/' + record['sha256']})
    return result


def require_pinned_bundle(bundle: Path, checksum: str, size: int):
    if bundle.stat().st_size != size:
        raise ValueError('Source bundle size mismatch')
    with bundle.open('rb') as stream:
        if hashlib.file_digest(stream, 'sha256').hexdigest() != checksum:
            raise ValueError('Source bundle SHA-256 mismatch')


def verify(bundle: Path, root: Path, checksum: str, size: int):
    require_pinned_bundle(bundle, checksum, size)
    fixed = {name: root / name for name in ['LICENSE', 'THIRD_PARTY_NOTICES.md']}
    fixed['devtools-lock.json'] = root / 'tools/devtools-lock.json'
    for name in ['prepare_devtools.py', 'prepare_devtools_sources.py', 'build_native.py', 'requirements-devtools.txt']:
        fixed['tools/' + name] = root / 'tools' / name
    for path in sorted((root / 'tools/native').glob('*')):
        if path.is_file():
            fixed['tools/native/' + path.name] = path
    ssh_lock = root / 'tools/ssh-client-lock.json'
    if ssh_lock.is_file():
        fixed['ssh-client-lock.json'] = ssh_lock
        fixed['tools/prepare_ssh_client.py'] = root / 'tools/prepare_ssh_client.py'
    expected = records_for(
        json.loads(fixed['devtools-lock.json'].read_bytes()),
        json.loads(ssh_lock.read_bytes()) if ssh_lock.is_file() else None,
    )
    archives = {record['archive']: record['sha256'] for record in expected}
    with zipfile.ZipFile(bundle) as archive:
        names = archive.namelist()
        wanted = set(fixed) | set(archives) | {'SOURCES.json', 'README.txt'}
        if len(names) != len(set(names)) or set(names) != wanted:
            raise ValueError('Missing, duplicate or unexpected source bundle member')
        for name, path in fixed.items():
            if archive.getinfo(name).file_size != path.stat().st_size:
                raise ValueError('Source input size mismatch: ' + name)
            if archive.read(name) != path.read_bytes():
                raise ValueError('Source input differs from current repository: ' + name)
        if archive.getinfo('SOURCES.json').file_size > 1024 * 1024:
            raise ValueError('Source manifest is too large')
        if json.loads(archive.read('SOURCES.json')) != expected:
            raise ValueError('Source manifest differs from current lock')
        for name, digest in archives.items():
            with archive.open(name) as stream:
                if hashlib.file_digest(stream, 'sha256').hexdigest() != digest:
                    raise ValueError('Internal source SHA-256 mismatch: ' + name)


def seed_base_sources(bundle: Path, root: Path, checksum: str, size: int) -> int:
    """Reuse source inputs from the previous release, then let the new build package them."""
    require_pinned_bundle(bundle, checksum, size)
    expected = records_for(json.loads((root / 'tools/devtools-lock.json').read_bytes()))
    cache = root / '.runtime-cache/devtools-sources'
    cache.mkdir(parents=True, exist_ok=True)
    seeded = 0
    with zipfile.ZipFile(bundle) as archive:
        names = archive.namelist()
        if len(names) != len(set(names)) or archive.getinfo('SOURCES.json').file_size > 1024 * 1024:
            raise ValueError('Invalid base source bundle members')
        if json.loads(archive.read('SOURCES.json')) != expected:
            raise ValueError('Base source manifest differs from current base lock')
        for name, digest in {record['archive']: record['sha256'] for record in expected}.items():
            target = cache / digest
            if target.exists():
                with target.open('rb') as stream:
                    if hashlib.file_digest(stream, 'sha256').hexdigest() == digest:
                        continue
            pending = target.with_suffix('.seed-partial')
            try:
                with archive.open(name) as source, pending.open('wb') as destination:
                    shutil.copyfileobj(source, destination)
                with pending.open('rb') as stream:
                    if hashlib.file_digest(stream, 'sha256').hexdigest() != digest:
                        raise ValueError('Internal source SHA-256 mismatch: ' + name)
                pending.replace(target)
                seeded += 1
            finally:
                pending.unlink(missing_ok=True)
    return seeded


def restore(root=ROOT, *, seed_cache=False):
    output = root / 'artifacts/devtools-corresponding-source.zip'
    output.parent.mkdir(parents=True, exist_ok=True)
    pending = output.with_suffix('.recovery-partial')
    try:
        request = urllib.request.Request(URL, headers={'User-Agent': 'mobile-codex-source-recovery/1'})
        with urllib.request.urlopen(request, timeout=180) as source, pending.open('wb') as target:
            if not source.geturl().startswith('https://'):
                raise ValueError('Source recovery requires HTTPS')
            total = 0
            while block := source.read(1024 * 1024):
                total += len(block)
                if total > SIZE:
                    raise ValueError('Source bundle exceeds pinned size')
                target.write(block)
        if seed_cache:
            seeded = seed_base_sources(pending, root, SHA256, SIZE)
            print(f'Recovered {seeded} pinned base archives from the verified v0.3.9 asset')
            return None
        verify(pending, root, SHA256, SIZE)
        pending.replace(output)
        print('Recovered fully verified corresponding sources from pinned v0.3.9 asset')
        return output
    finally:
        pending.unlink(missing_ok=True)


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--seed-cache', action='store_true', help='restore pinned inputs for a new source bundle')
    restore(seed_cache=parser.parse_args().seed_cache)
