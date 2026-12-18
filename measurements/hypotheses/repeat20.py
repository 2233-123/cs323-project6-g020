import json,hashlib,os,sys,tempfile,subprocess,io,contextlib
from pathlib import Path
from concurrent.futures import ThreadPoolExecutor
sys.path.insert(0,'hw1736/evaluation')
from run import run,check,compile_c,measure
from compare import check_build,programs
dest=Path("hw1736/infer1823")
prime=Path('hw1736/release.jar')
trial=dest/'shape.jar'
def sha(p):return hashlib.sha256(p.read_bytes()).hexdigest()
probe=json.loads((dest/'probes.json').read_bytes())['cases']
orig=json.loads(Path('hw1736/final.json').read_bytes())['cases']
team=json.loads(Path('hw1736/teamfinal.json').read_bytes())['cases']
assert sha(prime)=='81b8c96fdd872db96efbc6cc4a56a1b855fdcaddde2cf31901b28aa32583d38d'
out={'jars':{p.stem:sha(p) for p in (prime,trial)},'core':3,'rounds':20,'cases':{}}
def prepare(row):
 group,p,twin,data,timed=row
 name=p.stem
 w=work/name;w.mkdir()
 old=probe.get(name) or orig.get(name) or team[name]
 if group!='probe':assert sha(p)==old['source_sha256'] and [x.decode() for x in data]==old['inputs']
 answers=[x.encode() for x in old['answers']]
 exe,b=check_build(p,trial,w,data,answers)
 assert not b["errors"],(name,b['errors'])
 same=b['ir_sha256']==old['builds']['release']['ir_sha256']
 r={"group":group,"n":len(data),"source_sha256":sha(p),"same_ir":same,"builds":{"shape":b}}
 if group=='probe' or not same:print(name,"same" if same else "CHANGED",flush=True)
 batch=None
 if timed and twin is None:
  ref=compile_c(p,w)
  checked=compile_c(p,w,True)
  for x,a in zip(data,answers):
   check(ref,x,a);check(checked,x,a)
  base,rec=check_build(p,prime,w,data,answers)
  assert not rec["errors"] and rec['ir_sha256']==old['builds']['release']['ir_sha256']
  batch=(ref,{base:rec,exe:b},data[-1],answers[-1])
  r["builds"]["release"]=rec
 return name,r,batch
with tempfile.TemporaryDirectory() as tmp:
 work=Path(tmp)
 cases=[r for suite in ('all','team','patterns','general40') for r in programs(suite,Path('peer-check/problems'))]
 for name,r in probe.items():
  p=work/(name+'.spl')
  p.write_text(r['source'])
  cases.append(('probe',p,None,[(" ".join(map(str,v))+"\n").encode() for v in r['inputs']],True))
 cases=[r for r in cases if r[1].stem in ['life','sum_b','temp_b','even_b','floyd','coin_change','fold_map']]
 with ThreadPoolExecutor(3) as threads:jobs=list(threads.map(prepare,cases))
 os.sched_setaffinity(0,{3})
 for n,r,batch in jobs:
  if batch:
   with contextlib.redirect_stdout(io.StringIO()):measure(*batch,rounds=out['rounds'])
   print('time',n,*[round(r['builds'][k]['speedup'],4) for k in ['release','shape']],flush=True)
  out['cases'][n]=r
print(len(out['cases']),sum(r['n'] for r in out['cases'].values()))
(dest/"repeat20.json").write_text(json.dumps(out,indent=2))
