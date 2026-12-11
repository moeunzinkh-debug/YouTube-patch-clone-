#!/usr/bin/env python3
"""Fail-closed structural verification for a disposable patched Bilibili APK."""
from __future__ import annotations
import argparse, hashlib, json, re, zipfile
from pathlib import Path

SHA='03c02050381bc0b3f9d15e988dfec19a8bf16b58897c0e6288d176c45e4bafb4'
DEX=re.compile(r'classes(?:[2-9]|[1-9][0-9]+)?\.dex\Z')
EXT='Lapp/morphe/extension/bilibili/voiceover/BilibiliVoiceOver;'
EXPECTED={'onApplicationCreate','onActivityCreate','onSubtitleTracks','onPlaybackPosition'}

def sha(path):
 h=hashlib.sha256()
 with path.open('rb') as f:
  for chunk in iter(lambda:f.read(1024*1024),b''): h.update(chunk)
 return h.hexdigest()

def verify(original,patched,result):
 from androguard.core.apk import APK
 from androguard.core.dex import DEX as DexFile
 if sha(original)!=SHA: raise ValueError('Original APK hash mismatch')
 if sha(patched)==SHA: raise ValueError('Patched APK is byte-identical to the original')
 before,after=APK(str(original)),APK(str(patched))
 expected=('tv.danmaku.bili','9.23.0','9230300')
 actual=(after.get_package(),after.get_androidversion_name(),after.get_androidversion_code())
 if actual!=expected or (before.get_package(),before.get_androidversion_name(),before.get_androidversion_code())!=expected:
  raise ValueError(f'Unexpected package metadata: {actual}')
 payload=json.loads(result.read_text())
 encoded=json.dumps(payload,ensure_ascii=False)
 if 'Bilibili Khmer subtitle voice-over' not in encoded: raise ValueError('Patch result does not name the selector')
 classes=set(); calls=set(); host_calls=[]
 with zipfile.ZipFile(patched) as archive:
  if archive.testzip() is not None: raise ValueError('Patched APK contains a corrupt entry')
  for info in archive.infolist():
   if not DEX.fullmatch(info.filename): continue
   dex=DexFile(archive.read(info))
   for cls in dex.get_classes():
    owner=cls.get_name(); classes.add(owner)
    for method in cls.get_methods():
     code=method.get_code()
     if code is None: continue
     for ins in method.get_instructions():
      text=ins.get_output().replace(' ','')
      if EXT in text:
       match=re.search(r'->([A-Za-z0-9_$-]+)\(',text)
       if match: calls.add(match.group(1)); host_calls.append(f'{owner}->{method.get_name()}:{match.group(1)}')
 if EXT not in classes: raise ValueError('Bilibili extension class was not injected')
 missing=EXPECTED-calls
 if missing: raise ValueError(f'Missing extension host calls: {sorted(missing)}')
 return {'package':actual[0],'version':actual[1],'version_code':actual[2],'original_sha256':SHA,
         'patched_sha256':sha(patched),'extension_class':EXT,'verified_calls':sorted(calls),
         'host_call_sites':sorted(host_calls),'apk_execution':False,'installed':False}

def main():
 p=argparse.ArgumentParser(); p.add_argument('original',type=Path); p.add_argument('patched',type=Path); p.add_argument('result',type=Path); p.add_argument('output',type=Path); a=p.parse_args()
 report=verify(a.original,a.patched,a.result); a.output.parent.mkdir(parents=True,exist_ok=True); a.output.write_text(json.dumps(report,indent=2)+'\n'); print(json.dumps(report))
if __name__=='__main__': main()
