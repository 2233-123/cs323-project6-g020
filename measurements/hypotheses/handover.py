"""Rebuild-independent timing of possible historical compilers against the confirmed one."""
from pathlib import Path
from concurrent.futures import ThreadPoolExecutor
import sys,os,json,tempfile,hashlib,subprocess,contextlib,io
sys.path.insert(0,"hw1736/evaluation")
from compare import programs,reference_program,check_build
from run import measure
folder=Path("hw1736/infer1823")
jars=[Path("peer-check/peer.jar"),Path("ff53a12.jar"),Path("balanced/pair1456c.jar"),Path("hw1736/release.jar")]
sha=lambda p:hashlib.sha256(p.read_bytes()).hexdigest()
report={"jars":{p.stem:sha(p) for p in jars},"core":3,"rounds":6,"cases":{}}
def prepare(item):
 group,src,twin,data,_=item
 name=src.stem
 wd=work/name; wd.mkdir()
 ref,answers,issues=reference_program(src,twin,wd,data)
 row=dict(group=group,source_sha256=sha(src),inputs=[x.decode() for x in data],answers=[x.decode() for x in answers],ubsan_failures=issues,builds={})
 bins={}; seen={}; copies={}
 for jar in jars:
  k=jar.stem
  try:
   exe,rec=check_build(src,jar,wd,data,answers)
   row["builds"][k]=rec
   if not rec["errors"] and not issues:
    if rec["ir_sha256"] in seen:
     copies[k]=seen[rec["ir_sha256"]]
    else:
     seen[rec["ir_sha256"]]=k
     bins[exe]=rec
  except (RuntimeError,subprocess.TimeoutExpired) as e:
   row['builds'][k]={'errors':[['build',str(e)[:400]]]}
 row["shared_ir"]=copies
 print("checked",name,len(bins),"UB",issues,"failed",[k for k,b in row["builds"].items() if b["errors"]],flush=True)
 return name,row,(ref,bins,data[-1],answers[-1])
with tempfile.TemporaryDirectory() as tmp:
 work=Path(tmp)
 queue=[item for s in ("all","patterns","general40","team") for item in programs(s,Path("peer-check/problems")) if item[-1]]
 with ThreadPoolExecutor(3) as pool: tasks=list(pool.map(prepare,queue))
 assert len(set(n for n,r,p in tasks))==len(tasks)
 os.sched_setaffinity(0,{3})
 for n,r,p in tasks:
  if len(p[1]) and not r["ubsan_failures"]:
   with contextlib.redirect_stdout(io.StringIO()): measure(*p,rounds=report["rounds"])
   for key,source in r["shared_ir"].items():
    for q in ["cpu_us_c_spl","speedup","cv_percent_c_spl"]:r["builds"][key][q]=r["builds"][source][q]
  report["cases"][n]=r
  print("measured",n,*[round(b.get('speedup',0),3) for b in r['builds'].values()],flush=True)
  (folder/"handover-partial.json").write_text(json.dumps(report))
(folder/"handover.json").write_text(json.dumps(report,indent=2))
