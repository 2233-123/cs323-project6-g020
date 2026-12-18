import json,sys,hashlib,tempfile,os,subprocess
from pathlib import Path
sys.path.insert(0,"hw1736/evaluation")
from run import run,workloads
from compare import programs
root=Path('hw1736/infer1823')
rows=json.loads((root/'trial.json').read_bytes())['cases']
base=json.loads((root/'handover.json').read_bytes())['cases']
samples=json.loads((root/'probes.json').read_bytes())["cases"]
sources={src.stem:src for group in ("all","team","patterns","general40") for _,src,_,_,_ in programs(group,Path('peer-check/problems'))}
out={}
for n,r in rows.items():
 if r['same_ir']:continue
 with tempfile.TemporaryDirectory() as tmp:
  w=Path(tmp)
  if n in sources:p=sources[n]
  else:
   p=w/(n+".spl");p.write_text(samples[n]['source'])
  md={}
  for jar in (Path('hw1736/release.jar'),root/'shape.jar'):
   ir=run(['java','-Xmx128m','-cp',str(jar)+':'+os.environ['ANTLR_JAR'],'Main','--emit-ir',p]).stdout
   obj=w/'prog.o'
   run(['clang-19','-Wno-override-module','-x','ir','-O0','-c','-o',obj,'-'],ir)
   code=run(['objdump','-dr',obj]).stdout.split(b'Disassembly of section')[-1]
   md[jar.stem]={'ir':hashlib.sha256(ir).hexdigest(),'asm':hashlib.sha256(code).hexdigest(),'object':hashlib.sha256(obj.read_bytes()).hexdigest(),'size':obj.stat().st_size}
  out[n]=md
  print(n,md["shape"]["object"]==md["release"]["object"],md['shape']['asm']==md['release']['asm'])
(root/'asm.json').write_text(json.dumps(out,indent=2))
