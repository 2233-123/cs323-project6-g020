"""Controlled source or input perturbations. Run from the diagnostic VM work root."""
from pathlib import Path
import json,sys,os,hashlib,subprocess,tempfile,contextlib,io
from concurrent.futures import ThreadPoolExecutor
sys.path.insert(0,"hw1736/evaluation")
from run import workloads,measure,run,compile_c
from compare import check_build
dest=Path("hw1736/infer1823")
jars=[Path('peer-check/peer.jar'),Path('balanced/pair1456c.jar'),Path('hw1736/release.jar')]
sha=lambda b:hashlib.sha256(b).hexdigest()
pool={p.stem:(p.read_text(),rows) for g,p,rows in workloads('all')}
tests={}
def add(tag,base,src,inputs=None):
    tests[tag]=(base,src,inputs if inputs is not None else pool[base][1])
def edit(txt,old,new):
    assert txt.count(old)==1,old
    return txt.replace(old,new)
def same(tag,base,first,second,inputs=None):
    add(tag+"_a",base,first,inputs)
    add(tag+"_b",base,second,inputs)

# Same positive terms and modulus, only exchange addition operands.
v=pool["m5_condadd"][0]
same("sum","m5_condadd",v,edit(v,"s + a[i]","a[i] + s"))
# Extract a reused read into a local integer.
same("temp","m5_condadd",v,edit(v,"if (a[i] > 0)","int term = a[i]; if (term > 0)").replace("s + a[i]","s + term"))
# A constant trip count vs the same number read from input. Only change the hot loop.
for tag,base,old,new,value in [("join","candidate_join","while (j < 3)","while (j < limit)",3),
                               ("search","patch_match","matched < 4","matched < limit",4),
                               ("nearest","octagons","k <= 7","k <= limit",7)]:
    v,inputs=pool[base]
    v=edit(v,"int n = read();","int limit = read(); int n = read();")
    at=v.rindex(old)
    same(tag,base,v,v[:at]+v[at:].replace(old,new,1),[[value,*r] for r in inputs])
# Each residue is in [0,m), so this addition is in [0,2m-2].
v=pool["coin_change"][0]
same("residue","coin_change",v,edit(v,"ways[amount] = (ways[amount] + ways[amount - coin]) % 1000003;",
   "int z = ways[amount] + ways[amount - coin]; if (z >= 1000003) { z = z - 1000003; } ways[amount] = z;"))
# Equivalent data layout, two ways to express the stride.
v=pool["m4_stride"][0]
same("even","m4_stride",v,edit(v,"a[2 * i]","a[i + i]"))
# One compiled program, two distinct branch densities. Deliberately different answers.
v,inputs=pool["tokenizer"]
v=edit(v,"int n = read();","int threshold = read(); int n = read();")
v=v.replace("tokens[i] >= 10","tokens[i] >= threshold").replace("tokens[i] < 10","tokens[i] < threshold")
for t,x in [('a',10),('b',16)]:add('density_'+t,'tokenizer',v,[[x,*r] for r in inputs])

out={'core':3,'rounds':8,'jars':{j.stem:sha(j.read_bytes()) for j in jars},'cases':{}}
def prepare(tag):
    base,src,rows=tests[tag]
    w=stage/tag;w.mkdir()
    p=w/(tag+'.spl');p.write_text(src)
    data=[(' '.join(map(str,x))+'\n').encode() for x in rows]
    ref=compile_c(p,w);checked=compile_c(p,w,True)
    answers=[run([ref],x).stdout for x in data]
    assert all(run([checked],x).stdout==a for x,a in zip(data,answers))
    rec={'source':src,'base':base,'inputs':rows,'answers':[x.decode() for x in answers],'builds':{}}
    binaries={}
    for j in jars:
        try:
            exe,b=check_build(p,j,w,data,answers)
            ir=(w/(exe.name+'.ll')).read_text()
            b['br_i1']=ir.count('br i1 ')
            b['packed']=any(v in ir for v in ('<4 x i32>','<8 x i32>','<32 x i32>'))
            b['cttz']='call i32 @llvm.cttz' in ir
            if not b['errors']:binaries[exe]=b
        except (RuntimeError,subprocess.TimeoutExpired) as e:b={'errors':[['build',str(e)[:150]]]}
        rec['builds'][j.stem]=b
    print('checked',tag,len(binaries),flush=True)
    return tag,rec,(ref,binaries,data[-1],answers[-1])
with tempfile.TemporaryDirectory() as t:
    stage=Path(t)
    with ThreadPoolExecutor(3) as jobs: batches=list(jobs.map(prepare,tests))
    os.sched_setaffinity(0,{3})
    for tag,r,args in batches:
        if tag.endswith('_b') and not tag.startswith('density_'):
            assert out['cases'][tag[:-1]+'a']['answers']==r['answers']
        with contextlib.redirect_stdout(io.StringIO()): measure(*args,rounds=out["rounds"])
        print('timed',tag,*[round(v.get('speedup',0),3) for v in r['builds'].values()],flush=True)
        out['cases'][tag]=r
(dest/'probes.json').write_text(json.dumps(out,indent=2)+'\n')
