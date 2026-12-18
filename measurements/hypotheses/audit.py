"""Recompute G020 tables from recorded public snapshots and measured CPU times.
Run from the project root with Python 3.11+, NumPy and SciPy. No network access.
"""
import json, numpy as np, re, itertools as it, math, statistics as st
from scipy.stats import spearmanr, rankdata
from pathlib import Path
folder=Path('measurements')
output=folder/'hypotheses'
snaps=sorted(p for p in folder.glob('oj-20261218-*.json') if p.stem<='oj-20261218-182242')
def snap(path):
 d=json.loads(path.read_bytes());return {g['group']:np.array([g['speedups'][f'B{i:02d}'] for i in range(1,6)]) for g in d['rows']}
ds=[snap(p) for p in snaps]
now=ds[-1]
keys=sorted(now)
X=np.stack([now[k] for k in keys])
labs=['B01','B02','B03','B04','B05']
old=np.array([1.2997,1.1156,1.7944,1.0021,.8580])
curr=now['G020']; D=curr/old
moves=[]
for a,b,src,dst in zip(ds,ds[1:],snaps,snaps[1:]):
 for k in set(a).intersection(b):
  if np.any(a[k]!=b[k]):moves.append((k,src.stem[-6:],dst.stem[-6:],a[k],b[k]))
def ranks(x):
 return np.apply_along_axis(rankdata,0,x)
def resid(x,i,j):
 rem=[k for k in range(5) if k not in [i,j]]
 z=np.column_stack([np.ones(len(x)),x[:,rem]])
 pair=x[:,[i,j]]
 err=pair-z@np.linalg.lstsq(z,pair,rcond=None)[0]
 return np.corrcoef(err.T)[0,1]
R=ranks(X)
pairs=list(it.combinations(range(5),2))
coeff=np.corrcoef(R.T)
pc={f'{labs[i]}-{labs[j]}':dict(spearman=round(float(coeff[i,j]),6),partial=round(float(resid(R,i,j)),6),partial_at_first=round(float(resid(ranks(np.array(list(ds[0].values()))),i,j)),6),top_ten_overlap=len(set(X[:,i].argsort()[-10:])&set(X[:,j].argsort()[-10:]))) for i,j in pairs}
# Resample whole group rows to keep all five scores together.
rng=np.random.default_rng(20261218)
ci={k:[] for k in pc}
for _ in range(1000):
 sample=ranks(X[rng.integers(0,len(X),len(X))])
 for i,j in pairs:ci[f'{labs[i]}-{labs[j]}'].append(resid(sample,i,j))
for k,v in ci.items():pc[k]['resample_2_5_97_5']=np.round(np.percentile(v,[2.5,97.5]),4).tolist()
import json,math
from pathlib import Path
import numpy as np
P=Path('measurements')
read=lambda x:json.loads((P/(x+".json")).read_bytes())['cases']
wsl=read('aim40-target')
prior=read('aim40-final')
vm=read('zen-final')
dkeys=[]
A=[];Y=[];diff=[]
for n,r in wsl.items():
 if r['group']=='correctness': continue
 t=vm[n]
 assert r['source_sha256']==t['source_sha256'] and r['answers']==t['answers'] and t['inputs']==[' '.join(map(str,x))+'\n' for x in r['inputs']]
 assert r['builds']['ac']['ir_sha256']==t['builds']['pair1456c']['ir_sha256']
 assert r['builds']['target40']['ir_sha256']==t['builds']['goal']['ir_sha256']
 a=r['builds'];b=t['builds']
 if 'speedup' not in a['ac']:
    assert a['ac']['ir_sha256']==a['target40']['ir_sha256']==prior[n]['builds']['ac']['ir_sha256']
    aa=[prior[n]['builds']['ac']['speedup']]*2
 else:aa=[a[k]['speedup'] for k in ['ac','target40']]
 A.append(aa)
 Y.append([b[k]['speedup'] for k in ['pair1456c','goal']])
 diff.append(a['ac']['ir_sha256']!=a['target40']['ir_sha256'])
 dkeys.append(n)
A=np.array(A);Y=np.array(Y);diff=np.array(diff)
def cross(x,y,mode):
 distance=np.sqrt(np.sum((np.log(x)[:,None,:]-np.log(y)[None,:,:])**2,axis=2))
 rk=(distance<np.diag(distance)[:,None]).sum(1)+1
 out={}
 for k,mask in [('all',np.ones(len(x),dtype=bool)),('changed',diff),('same',~diff)]:
  out[k]=dict(n=int(mask.sum()),top1=int(sum(rk[mask]<=1)),top3=int(sum(rk[mask]<=3)),top5=int(sum(rk[mask]<=5)),median=float(np.median(rk[mask])))
 return out,rk,distance
xy,rank,dmat=cross(A,Y,'ws2vm')
yx,_,_=cross(Y,A,'vm2ws')
single,_,_=cross(A[:,0:1],Y[:,0:1],'single')
from collections import Counter
import csv,hashlib
def dump(name,d): (output/name).write_text(json.dumps(d,indent=2,ensure_ascii=False)+"\n",encoding='utf8')
def savecsv(name,headers,rows):
 with (output/name).open('w',encoding='utf-8-sig',newline='') as f:
  w=csv.writer(f);w.writerow(headers);w.writerows(rows)
snapshots=[]
for path in snaps:
 x=json.loads(path.read_bytes())
 snapscores=next(v for v in x['rows'] if v['group']=='G020')
 assert np.allclose([snapscores['speedups'][k] for k in labs],curr)
 snapshots.append(dict(file=path.name,updated_at=x['updated_at'],N=len(x['rows']),G020=snapscores,hash=hashlib.sha256(path.read_bytes()).hexdigest()))
summary={}
for i,k in enumerate(labs):
 x=X[:,i]
 q=np.percentile(x,[0,10,25,50,75,90,100])
 summary[k]=dict(quantiles=q.tolist(),not_above_1=int(sum(x<=1)),at_least_3=int(sum(x>=3)),at_least_4=int(sum(x>=4)),at_least_5=int(sum(x>=5)),top_to_median=max(x)/np.median(x),previous=old[i],ac=curr[i],response=D[i],rank=int(1+sum(x>curr[i])))
dump('board.json',dict(snapshots=snapshots,summary=summary,associations=pc,intervals_changed=len(moves),distinct_groups_changed=len({v[0] for v in moves})))
savecsv('changes.csv',['组','前快照(文件时分秒)','后快照(文件时分秒)']+[k+t for t in ['原S','新S','相对变化%'] for k in labs],[[k,s,e,*np.round(a,6),*np.round(b,6),*np.round((b/a-1)*100,3)] for k,s,e,a,b in moves])
savecsv('blind-check.csv',['WSL 输入程序','VM 第一候选','正确程序在候选列表里的位置','WSL AC','WSL Goal40','VM AC','VM Goal40','两版本IR是否不同'],[[n,dkeys[dmat[i].argmin()],rank[i],*np.round(A[i],6),*np.round(Y[i],6),bool(diff[i])] for i,n in enumerate(dkeys)])
dump('blind-check.json',dict(method='Euclidean distance between log speedups, exact compiler and workload IR confirmed. Same candidates on both sides.',WSL_to_VM=xy,VM_to_WSL=yx,AC_only=single,absolute_log_change_quantiles=np.percentile(abs(np.log(Y/A)),[25,50,75,90,95]).tolist()))
print(summary)

handover=json.loads((output/'handover.json').read_bytes())
def valid_for(r,rev):
 return not r['ubsan_failures'] and all(('speedup' in r['builds'][j] and not r['builds'][j]['errors']) for j in (rev,'pair1456c'))
def harvest(rev):
 out={}
 for name,r in handover['cases'].items():
  if not valid_for(r,rev):continue
  b=r['builds']
  out[name]=(b[rev]['speedup'],b['pair1456c']['speedup'],b['release'].get('speedup',None))
 return out
def distances(entry,target):
 x=np.array(entry[:2]); y=np.array(target)
 return math.sqrt(np.mean(np.log(x/y)**2))
def criteria(n,i,results):
 a,b=results[n][:2]
 return max(a/old[i],old[i]/a,b/curr[i],curr[i]/b,(b/a)/D[i],D[i]/(b/a))
def showtable(tests):
 print('valid:',len(tests))
 for i,k in enumerate(labs):
  print(k,'lowest RMS')
  print(' | '.join(f'{n} {tests[n][0]:.2f}/{tests[n][1]:.2f}/{tests[n][2]:.2f} err {math.expm1(distances(tests[n],(old[i],curr[i]))):.0%} max {criteria(n,i,tests)-1:.0%}' for n in sorted(tests,key=lambda n:distances(tests[n],(old[i],curr[i])))[:6] if tests[n][2] is not None))
  print([(factor,[n for n in tests if criteria(n,i,tests)<=factor]) for factor in [1.1,1.15,1.2]])

import csv,math,json,hashlib
from pathlib import Path
name_map=json.loads(r'''{"correlation":"信号互相关","edit_distance":"编辑距离","walk":"链表遍历","merge_sort":"归并排序","escape":"定点迭代","fold_map":"逐点折叠映射","differences":"相邻差分","short_windows":"变长窗口","heap_sort":"堆排序","coin_change":"零钱组合","matmul_ijk":"矩阵乘 ijk","matmul_ikj":"矩阵乘 ikj","blur":"二维卷积","quicksort":"快排","knapsack":"0-1 背包","sieve":"筛法","floyd":"Floyd","particles":"结构体粒子模拟","fir":"五抽头 FIR","lcg_mix":"混合递推","fsm":"状态机","bfs":"BFS","matrix_chain":"矩阵链","components":"并查集","kmp":"KMP","shell_sort":"希尔排序","sparse":"稀疏矩阵乘向量","rectangle":"最大矩形","grid_path":"网格路径","segments":"线段树","prediction":"多阈值统计","audio_feedback":"有符号反馈量化","rolling_register":"多状态移位递推","striped_dp":"固定间距倒序 DP","relaxation":"二维松弛迭代","viterbi":"最小代价状态转移","ring_buffer":"环形缓冲区","tiny_dot":"短点积","telemetry":"结构体传感器","sparse_events":"稀疏事件统计","bottleneck":"最宽路径","stair_cost":"反向最短代价","motion_sad":"逐行倒序绝对差","parity_scan":"步长 2 成对扫描","triangle":"三角形路径 DP","radix":"基数排序","life":"细胞自动机","intervals":"加权区间调度","distance_field":"双向距离变换","delta_decode":"差分解码","grid_flood":"网格队列遍历","topological":"拓扑排序","block_rank":"分块前两名","sparse_vote":"稀疏投票","adaptive_rgb":"三通道反馈","scatter_bins":"散点计数","component_fill":"连通区域填充","candidate_join":"候选去重","rle_runs":"游程统计","small_sort":"小块插入排序","rule_table":"规则表匹配","edge_relax":"图边松弛","open_table":"开放寻址","interval_union":"区间合并","patch_match":"短串前缀匹配","union_grid":"网格标签更新","tokenizer":"数字分词","cluster_access":"邻域聚类","utf_scan":"多字节序列扫描","small_histogram":"分组直方图","fold_back":"栈式合并","shift_match":"移位匹配","prefix_queue":"二叉队列遍历","merge_streams":"三路有序归并","prefix_tree":"树状数组","octagons":"八点最近邻","segment_filter":"预算分段","tracking":"跨函数轨迹更新","window_product":"窗口点积","mst":"最小生成树","m0_control":"数组递增","m1_clamp":"绝对值","m2_maxred":"最大值规约","m3_shift":"滑动窗口","m4_stride":"步长 2 访存","m5_condadd":"条件累加","n4_hash":"哈希递推","n5_select":"数组线性变换","r1_short":"短内循环","signed_dot":"有符号点积","b01_matmul_ijk":"矩阵乘 ijk","b02_matmul_ikj":"矩阵乘 ikj","b03_conv2d":"二维卷积","b04_quicksort":"快排","b05_dp_knapsack":"倒序背包","b06_sieve_nt":"筛法与幂","b07_floyd_graph":"Floyd","b08_struct_physics":"结构体粒子模拟","b09_param_array_dsp":"数组传参 FIR","b10_lcg_hash_mix":"混合递推","b11_mergesort_rec":"归并排序","b12_branch_fsm":"状态机","balance_run":"带反馈的水平估计","pair_energy":"成对差分能量","bin_router":"分桶计数","chunk_peak":"23 项窗口最值","walk_sum":"指针跳转与更新","channel_mix":"非方阵通道混合","overlap_windows":"重叠窗口"}''')
def savecsv(name,headers,rows):
 with (output/name).open('w',encoding='utf-8-sig',newline='') as f:
  w=csv.writer(f);w.writerow(headers);w.writerows(rows)
def get(name):return json.loads((output/name).read_bytes())
probe=get("probes.json")
preh=get("matched.json")
docs=get("sources.json")
assert handover["jars"]["peer"]==json.loads((folder/"vec-main.json").read_bytes())['jars']['peer']
assert handover["jars"]["pair1456c"]==probe["jars"]["pair1456c"]==preh["jars"]["pair1456c"]
assert handover['jars']['release']==probe['jars']['release']==json.loads((folder/'zen-final.json').read_bytes())['jars']['release']
for name,v in docs.items():assert hashlib.sha256((output/(name+'.zip')).read_bytes()).hexdigest()==v['source_zip_sha256']
for data in [handover,preh,probe]:
 for n,r in data["cases"].items():
  t=None
  for k,b in r['builds'].items():
   if not 'speedup' in b:
    assert b['errors'] or r.get('ubsan_failures')
    continue
   c,p=zip(*b['cpu_us_c_spl'])
   assert len(c)==data["rounds"] and not b['errors'] and not r.get('ubsan_failures') and math.isclose(st.mean(c)/st.mean(p),b['speedup'])
   assert t==None or t==c
   t=c
for n,r in handover['cases'].items():
 assert r['answers']==preh['cases'][n]['answers'] and r['source_sha256']==preh['cases'][n]['source_sha256'] and r['inputs']==preh['cases'][n]['inputs']
 assert r['builds']['pair1456c']['ir_sha256']==preh['cases'][n]['builds']['pair1456c']['ir_sha256']
for n,r in probe["cases"].items():
 if n.endswith("_b") and n!='density_b':
  assert r['answers']==probe['cases'][n[:-1]+'a']['answers'] and r['inputs']==probe['cases'][n[:-1]+'a']['inputs']
 if n=='density_b':assert all(b['ir_sha256']==probe['cases']['density_a']['builds'][k]['ir_sha256'] for k,b in r['builds'].items())
def probe_rows():
 for n,r in probe['cases'].items():
  bs=r['builds']
  for k,b in bs.items():
   c,p=zip(*b['cpu_us_c_spl'])
   yield [n,r['base'],k,round(st.mean(c)/1000,4),round(st.mean(p)/1000,4),round(b['speedup'],5),round(b['cv_percent_c_spl'][1],2),b['ir_sha256'],b['packed'],b['cttz']]
savecsv('probes.csv',['测试','原始程序','编译器','C CPU ms','SPL CPU ms','加速比','耗时CV%','IR SHA256','含向量','含位扫描'],probe_rows())
tables={};rows=[]
for rev in ('peer','ff53a12'):
 t=harvest(rev)
 tables[rev]={}
 for i,k in enumerate(labs):
  agg=[]
  for n,vals in t.items():
   a,b,z=vals
   rr=handover["cases"][n]
   dist=distances(vals,[old[i],curr[i]])
   worst=criteria(n,i,t)
   high=max(rr['builds'][v]['cv_percent_c_spl'][1] for v in [rev,'pair1456c'])
   agg.append(dict(name=n,cn=name_map[n],start=a,ac=b,zen=z,change=b/a-1,raw_distance=dist,max_factor=worst,cv=high))
  agg.sort(key=lambda r:r['max_factor'])
  for r in agg:rows.append([rev,k,r['name'],r['cn'],round(r['start'],5),round(r['ac'],5),round(r['zen'],5),round(r['change']*100,2),round(r['max_factor'],5),round(r["cv"],3)])
  tables[rev][k]=agg
savecsv('candidates.csv',['旧版选取','线上项','本地程序','说明','旧版S','AC版S','Zen40版S','旧版到AC变化%','最差倍数偏离（1为理想重合）','旧版或AC最大CV%'],rows)
(output/'comparison.json').write_text(json.dumps(tables,indent=1,ensure_ascii=False),encoding='utf8')
for rev in tables:
 print(rev)
 for k,t in tables[rev].items():
  print(k,[(r['name'],round(r['max_factor'],3)) for r in t[:5]], '15%',sum(r['max_factor']<=1.15 for r in t),'20%',sum(r['max_factor']<=1.2 for r in t))
print('verified')

from pathlib import Path
import json,hashlib,csv,statistics as st, math,zipfile
base=Path('measurements/hypotheses')
def get(k):return json.loads((base/(k+'.json')).read_bytes())
r=get('trial')
a=get('asm')
for k in ['oldtests','checks','specific']:
 d=get(k)
 assert d['jar']==r['jars']['shape']
 print(k,len(d['cases']),sum(q.get("rows",q.get('n',q.get("count"))) for q in d['cases'].values()))
print(len(r['cases']),sum(q['n'] for q in r['cases'].values()))
for n in [n for n,v in r['cases'].items() if not v['same_ir']]:
 assert n in a and a[n]['shape']['ir']==r['cases'][n]['builds']['shape']['ir_sha256']
print('object difference',[key for key,d in a.items() if d['shape']['object']!=d['release']['object']])
for d in [r,get('repeat'),get('repeat20')]:
 assert d['jars']==r['jars']
 for n,x in d['cases'].items():
  c=None
  for k,b in x["builds"].items():
   assert not b['errors']
   if 'speedup' not in b:continue
   c0,y=zip(*b['cpu_us_c_spl'])
   assert len(y)==d['rounds'] and math.isclose(b['speedup'],st.mean(c0)/st.mean(y)) and (c is None or c0==c)
   c=c0
  if n in ('even_b','temp_b','sum_b','floyd','life','fold_map','residue_a','coin_change'):
   print(d['rounds'],n,*[(k,round(b.get('speedup',0),4),round(b.get('cv_percent_c_spl',[0,0])[1],1)) for k,b in x['builds'].items()])
for name in ['balanced','zen40','shape40']:
 p=Path(name,'submission.zip')
 print(p,hashlib.sha256(p.read_bytes()).hexdigest())
 with zipfile.ZipFile(p) as z:
  assert len(z.namelist())==9 and all((Path(name)/n).read_bytes()==z.read(n) for n in z.namelist())
  l=[s for n in z.namelist() for s in z.read(n).decode().splitlines()]
  clean=[s for s in l if not s.lstrip().startswith(("//","/*","*"))]
  print(len(l),len(clean),sum(bool(s.strip()) for s in clean))
for n,v in r['cases'].items():
 assert "shape" in v["builds"]
 if v['same_ir']:assert n not in a
 else:assert n in a
s=Path('shape40/submission.zip')
assert hashlib.sha256(s.read_bytes()).hexdigest()=='41e6d00c6c496e31c10f2d69bee68cec5e2ce0e18f43f35ca707f67837d44f67'
assert r['jars']['shape']=='d68850c484ea02c005fb0b1c7b94b0c5d2855922103962c8d8c1af31200d6122'
for k in ('oldtests','checks','specific'):
 for n,b in get(k)['cases'].items():
  assert set(b.get('modes',b.get('sha',{})))=={'portable','native'},(k,n)
for n,v in get('repeat20')['cases'].items():
 a0=v['builds']['release'];b=v['builds']['shape']
 assert a0['ir_sha256'] in [get('handover')['cases'].get(n,{}).get('builds',{}).get('release',{}).get('ir_sha256'),get('probes')['cases'].get(n,{}).get('builds',{}).get('release',{}).get('ir_sha256')]
 assert r['cases'][n]['builds']['shape']['ir_sha256']==b['ir_sha256']
 print(n,round(100*(b['speedup']/a0['speedup']-1),2),'%',round(st.mean(x[1] for x in a0['cpu_us_c_spl'])/1000,2),round(st.mean(x[1] for x in b['cpu_us_c_spl'])/1000,2))
print('ALL OK')
