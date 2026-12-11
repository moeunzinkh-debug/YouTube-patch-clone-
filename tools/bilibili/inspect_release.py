#!/usr/bin/env python3
"""Bounded static inspection of the SHA-pinned Bilibili pre-release APK."""
from __future__ import annotations
import argparse, gc, hashlib, json, re, subprocess, zipfile
from pathlib import Path

NAME='_9.23.0.apk'; SIZE=256476866
SHA256='03c02050381bc0b3f9d15e988dfec19a8bf16b58897c0e6288d176c45e4bafb4'
DEX=re.compile(r'classes(?:[2-9]|[1-9][0-9]+)?\.dex\Z')
MODEL=('Lcom/bapis/bilibili/community/service/dm/v1/VideoSubtitle;',
       'Lcom/bapis/bilibili/community/service/dm/v1/SubtitleItem;',
       'Lcom/bapis/bilibili/subtitle/VideoSubtitle;','Lcom/bapis/bilibili/subtitle/SubtitleItem;')
MODEL_METHOD=re.compile(r'getSubtitles(?:List|Count)?|getSubtitleUrl|getLan|getId(?:Str)?')
POSITION=re.compile(r'^(?:get|current|position|progress|seek).*(?:position|progress|time)|^(?:get)?currentposition(?:ms)?$',re.I)
PLAYER_OWNER=re.compile(r'(?:player|playback|media3|ijk)',re.I)
SUB_OWNER=re.compile(r'(?:subtitle|caption)',re.I)
SAFE=re.compile(r'^[A-Za-z0-9_/$;<>.()\[\]-]{1,400}$')
ANDROID='{http://schemas.android.com/apk/res/android}'

def sha(path):
 h=hashlib.sha256()
 with path.open('rb') as f:
  for c in iter(lambda:f.read(1024*1024),b''): h.update(c)
 return h.hexdigest()

def checked(path):
 if path.name!=NAME or path.stat().st_size!=SIZE or sha(path)!=SHA256: raise ValueError('APK does not match pinned release asset')

def sig(apksigner,path,min_sdk):
 r=subprocess.run([apksigner,'verify','--verbose','--print-certs','--min-sdk-version',str(min_sdk),str(path)],capture_output=True,text=True,timeout=180)
 t=r.stdout+'\n'+r.stderr
 return {'verified':r.returncode==0,'sha256':sorted(set(x.lower() for x in re.findall(r'certificate SHA-256 digest:\s*([0-9a-f]{64})',t,re.I))),
         'sha1':sorted(set(x.lower() for x in re.findall(r'certificate SHA-1 digest:\s*([0-9a-f]{40})',t,re.I)))}

def details(method,dex_name):
 code=method.get_code(); ops=[]; invokes=[]
 if code:
  for i in method.get_instructions():
   op=i.get_name(); operand=i.get_output().replace(' ','')
   ops.append(op)
   if op.startswith('invoke-') and SAFE.fullmatch(operand): invokes.append(operand)
 return {'dex':dex_name,'access':method.get_access_flags_string(),'registers':code.get_registers_size() if code else 0,
         'opcodes':ops[:200],'invoke_references':invokes[:120]}

def inspect(path,apksigner):
 from androguard.core.apk import APK
 from androguard.core.dex import DEX as DexFile
 from loguru import logger
 logger.remove(); checked(path); apk=APK(str(path))
 if not apk.is_valid_APK(): raise ValueError('Invalid APK')
 min_sdk=int(apk.get_min_sdk_version() or '21'); dex_meta=[]; libs=[]; resources=[]
 model_methods={}; subtitle_consumers={}; position_methods={}; player_ui={}
 with zipfile.ZipFile(path) as z:
  names=z.namelist()
  if len(names)!=len(set(names)) or z.testzip() is not None: raise ValueError('Invalid or duplicate APK entries')
  libs=sorted(n for n in names if n.startswith('lib/') and n.endswith('.so'))
  resources=sorted(n for n in names if ('subtitle' in n.lower() or 'caption' in n.lower()) and len(n)<220)[:120]
  for info in z.infolist():
   if not DEX.fullmatch(info.filename): continue
   if not 0<info.file_size<=160*1024*1024: raise ValueError('Unexpected DEX size')
   dex_meta.append({'name':info.filename,'bytes':info.file_size}); dex=DexFile(z.read(info))
   for cls in dex.get_classes():
    owner=cls.get_name()
    for method in cls.get_methods():
     name=method.get_name(); desc=re.sub(r'\s+','',method.get_descriptor()); ident=f'{owner}->{name}{desc}'
     if len(ident)>400 or not SAFE.fullmatch(ident): continue
     if owner in MODEL and MODEL_METHOD.match(name): model_methods[ident]=details(method,info.filename)
     code=method.get_code(); invokes_model=False
     if code:
      for ins in method.get_instructions():
       if ins.get_name().startswith('invoke-') and any(x in ins.get_output() for x in MODEL): invokes_model=True; break
     if invokes_model and owner.startswith('Lcom/bilibili/'):
      subtitle_consumers[ident]=details(method,info.filename)
     if PLAYER_OWNER.search(owner) and POSITION.search(name):
      position_methods[ident]=details(method,info.filename)
     if owner.startswith('Lcom/bilibili/') and PLAYER_OWNER.search(owner) and ('Landroid/view/View;' in desc or re.search(r'(?:control|toolbar|overlay|panel|widget|fullscreen)',owner,re.I)) and re.search(r'(?:show|create|bind|attach|view|control|panel|resume)',name,re.I):
      player_ui[ident]=details(method,info.filename)
   del dex; gc.collect()
 checked(path)
 def limited(d,n): return dict(sorted(d.items())[:n])
 return {'scope':'SHA-pinned static inspection only; no APK execution, account access or media requests.',
  'source':{'release_tag':'Bilibili','asset_id':863751317,'filename':NAME,'bytes':SIZE,'sha256':SHA256},
  'package':apk.get_package(),'version_name':apk.get_androidversion_name(),'version_code':apk.get_androidversion_code(),
  'min_sdk':min_sdk,'target_sdk':apk.get_target_sdk_version(),'application':apk.get_attribute_value('application','name'),'main_activity':apk.get_main_activity(),
  'signer':sig(apksigner,path,min_sdk),'permissions':sorted(p for p in apk.get_permissions() if p in {'android.permission.INTERNET','android.permission.RECORD_AUDIO'}),
  'dex_files':dex_meta,'native_libraries':{'count':len(libs),'abis':sorted(set(n.split('/')[1] for n in libs))},'resource_candidates':resources,
  'exact_model_methods':limited(model_methods,200),'subtitle_consumers':limited(subtitle_consumers,250),
  'position_method_count':len(position_methods),'position_methods':limited(position_methods,300),
  'player_ui_method_count':len(player_ui),'player_ui_methods':limited(player_ui,250),
  'caveat':'Static identifiers do not prove runtime reachability. The patch must fail closed on every exact-version fingerprint and report missing subtitle/CC tracks.'}

def main():
 p=argparse.ArgumentParser(); p.add_argument('apk',type=Path); p.add_argument('output',type=Path); p.add_argument('--apksigner',required=True); a=p.parse_args()
 r=inspect(a.apk,a.apksigner); a.output.parent.mkdir(parents=True,exist_ok=True); a.output.write_text(json.dumps(r,indent=2)+'\n')
 print(json.dumps({k:r[k] for k in ('package','version_name','version_code','min_sdk','position_method_count','player_ui_method_count','signer')}))
if __name__=='__main__': main()
