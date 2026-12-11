#!/usr/bin/env python3
"""Bounded static inspection of the SHA-pinned Bilibili pre-release APK."""
from __future__ import annotations
import argparse
import gc
import hashlib
import json
import re
import subprocess
import zipfile
from collections import Counter
from pathlib import Path

NAME = '_9.23.0.apk'
SIZE = 256476866
SHA256 = '03c02050381bc0b3f9d15e988dfec19a8bf16b58897c0e6288d176c45e4bafb4'
DEX = re.compile(r'classes(?:[2-9]|[1-9][0-9]+)?\.dex\Z')
SUBTITLE = re.compile(r'subtitle|caption|closed.?caption|webvtt|\bvtt\b|\bsrt\b|danmaku|danmu', re.I)
PLAYER = re.compile(r'player|playback|videoview|media(?:player|control)|progress|seek', re.I)
METHOD = re.compile(r'get|set|load|show|hide|select|switch|update|render|parse|start|stop|seek|progress|position|duration|subtitle|caption', re.I)
SAFE = re.compile(r'^[A-Za-z0-9_/$;<>.()\[\]-]{1,260}$')
SENSITIVE = re.compile(r'https?|token|secret|password|credential|api.?key|bearer', re.I)
ANDROID = '{http://schemas.android.com/apk/res/android}'


def digest(path: Path) -> str:
    h = hashlib.sha256()
    with path.open('rb') as stream:
        for chunk in iter(lambda: stream.read(1024 * 1024), b''):
            h.update(chunk)
    return h.hexdigest()


def checked(path: Path) -> None:
    if path.name != NAME or path.stat().st_size != SIZE or digest(path) != SHA256:
        raise ValueError('APK does not match the pinned Bilibili release asset')


def safe(value: str) -> bool:
    return bool(SAFE.fullmatch(value)) and not SENSITIVE.search(value)


def signer(apksigner: str, path: Path, min_sdk: int) -> dict:
    result = subprocess.run([apksigner, 'verify', '--verbose', '--print-certs', '--min-sdk-version', str(min_sdk), str(path)],
                            capture_output=True, text=True, timeout=180, check=False)
    text = result.stdout + '\n' + result.stderr
    return {
        'verified': result.returncode == 0,
        'sha256': sorted(set(x.lower() for x in re.findall(r'certificate SHA-256 digest:\s*([0-9a-f]{64})', text, re.I))),
        'sha1': sorted(set(x.lower() for x in re.findall(r'certificate SHA-1 digest:\s*([0-9a-f]{40})', text, re.I))),
    }


def inspect(path: Path, apksigner: str) -> dict:
    from androguard.core.apk import APK
    from androguard.core.dex import DEX as DexFile
    from loguru import logger
    logger.remove()
    checked(path)
    apk = APK(str(path))
    if not apk.is_valid_APK():
        raise ValueError('Invalid APK')
    min_sdk = int(apk.get_min_sdk_version() or '21')
    classes = {'subtitle': set(), 'player': set()}
    methods = {'subtitle': set(), 'player': set()}
    candidates, callers = {}, set()
    counts = Counter()
    dex_files, native = [], []
    resources = []
    with zipfile.ZipFile(path) as archive:
        names = archive.namelist()
        if len(names) != len(set(names)) or archive.testzip() is not None:
            raise ValueError('Invalid or duplicate APK entries')
        native = sorted(name for name in names if name.startswith('lib/') and name.endswith('.so'))
        resources = sorted(name for name in names if (name.startswith('res/') or name.startswith('assets/'))
                           and SUBTITLE.search(name) and len(name) <= 220)[:300]
        for info in archive.infolist():
            if not DEX.fullmatch(info.filename):
                continue
            if not 0 < info.file_size <= 160 * 1024 * 1024:
                raise ValueError('Unexpected DEX size')
            dex_files.append({'name': info.filename, 'bytes': info.file_size})
            dex = DexFile(archive.read(info))
            for text in dex.get_strings():
                if isinstance(text, str) and SUBTITLE.search(text): counts['subtitle_related_strings'] += 1
                if isinstance(text, str) and PLAYER.search(text): counts['player_related_strings'] += 1
            for cls in dex.get_classes():
                owner = cls.get_name()
                is_sub, is_player = bool(SUBTITLE.search(owner)), bool(PLAYER.search(owner))
                if is_sub and safe(owner): classes['subtitle'].add(owner)
                if is_player and safe(owner): classes['player'].add(owner)
                for method in cls.get_methods():
                    name = method.get_name()
                    descriptor = re.sub(r'\s+', '', method.get_descriptor())
                    identifier = f'{owner}->{name}{descriptor}'
                    if is_sub and safe(identifier): methods['subtitle'].add(identifier)
                    if is_player and METHOD.search(name) and safe(identifier): methods['player'].add(identifier)
                    code = method.get_code()
                    if code is None or not safe(identifier):
                        continue
                    refs, opcodes, invokes_subtitle = [], [], False
                    for instruction in method.get_instructions():
                        op = instruction.get_name()
                        operand = instruction.get_output().replace(' ', '')
                        if is_sub and METHOD.search(name):
                            opcodes.append(op)
                            if op.startswith('invoke-') and safe(operand): refs.append(operand)
                        if op.startswith('invoke-') and SUBTITLE.search(operand):
                            invokes_subtitle = True
                            if safe(operand): callers.add((identifier, operand))
                    if is_sub and METHOD.search(name):
                        candidates[identifier] = {'dex': info.filename, 'access': method.get_access_flags_string(),
                                                  'registers': code.get_registers_size(), 'opcodes': opcodes[:160],
                                                  'invoke_references': refs[:80]}
                    if invokes_subtitle: counts['methods_invoking_subtitle_identifiers'] += 1
            del dex
            gc.collect()
    manifest = apk.get_android_manifest_xml()
    metadata = []
    for node in manifest.iter('meta-data'):
        name = node.get(ANDROID + 'name', '')
        if (SUBTITLE.search(name) or PLAYER.search(name)) and safe(name): metadata.append(name)
    checked(path)
    return {
        'scope': 'SHA-pinned Bilibili release APK; identifiers only; no execution, accounts, media requests or APK modification.',
        'source': {'release_tag': 'Bilibili', 'asset_id': 863751317, 'filename': NAME, 'bytes': SIZE, 'sha256': SHA256},
        'package': apk.get_package(), 'version_name': apk.get_androidversion_name(),
        'version_code': apk.get_androidversion_code(), 'min_sdk': min_sdk,
        'target_sdk': apk.get_target_sdk_version(), 'application': apk.get_attribute_value('application', 'name'),
        'main_activity': apk.get_main_activity(), 'signer': signer(apksigner, path, min_sdk),
        'permissions': sorted(p for p in apk.get_permissions() if p in {'android.permission.INTERNET','android.permission.RECORD_AUDIO'}),
        'dex_files': dex_files, 'native_libraries': {'count': len(native), 'abis': sorted(set(n.split('/')[1] for n in native))},
        'resource_candidates': resources, 'manifest_metadata_candidates': sorted(set(metadata)),
        'counts': dict(sorted(counts.items())),
        'matched_class_counts': {key: len(value) for key, value in classes.items()},
        'matched_classes': {key: sorted(value)[:500] for key, value in classes.items()},
        'matched_method_counts': {key: len(value) for key, value in methods.items()},
        'matched_methods': {key: sorted(value)[:800] for key, value in methods.items()},
        'subtitle_method_candidates': dict(sorted(candidates.items())),
        'subtitle_callers': [{'caller': caller, 'invoke': invoke} for caller, invoke in sorted(callers)[:500]],
        'caveat': 'Static identifiers do not prove runtime reachability. Subtitle acquisition, player timing and overlay insertion require exact-version review and fixture patching.',
    }


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument('apk', type=Path)
    parser.add_argument('output', type=Path)
    parser.add_argument('--apksigner', required=True)
    args = parser.parse_args()
    report = inspect(args.apk, args.apksigner)
    args.output.parent.mkdir(parents=True, exist_ok=True)
    args.output.write_text(json.dumps(report, indent=2) + '\n')
    print(json.dumps({'package': report['package'], 'version': report['version_name'], 'code': report['version_code'],
                      'classes': report['matched_class_counts'], 'methods': report['matched_method_counts'],
                      'subtitle_candidates': len(report['subtitle_method_candidates']), 'signer': report['signer']}))


if __name__ == '__main__':
    main()
