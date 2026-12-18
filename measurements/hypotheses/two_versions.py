"""Cross-check structural hypotheses using just the two historical G020 submissions."""
import csv
import json
import statistics as st
from pathlib import Path

HERE=Path(__file__).resolve().parent
DATA=HERE.parent
VERSIONS=('peer','pair1456c')
# Order is B01 to B05. Four digits as recorded in the original G020 handover and AC report.
TARGETS=[(1.2997,1.6489),(1.1156,1.6091),(1.7944,1.4135),(1.0021,1.1067),(.8580,2.5604)]


def read(path):
    return json.loads(path.read_bytes())


def gap(p,q):
    x,y=p
    a,b=q
    return max(x/a,a/x,y/b,b/y,(y/x)/(b/a),(b/a)/(y/x))


def measured(d):
    out={}
    for n,c in d['cases'].items():
        builds=[c['builds'][k] for k in VERSIONS]
        if c['ubsan_failures'] or any(b['errors'] or 'speedup' not in b for b in builds):
            continue
        for b in builds:
            x,y=zip(*b['cpu_us_c_spl'])
            assert len(x)==d['rounds'] and abs(st.mean(x)/st.mean(y)-b['speedup'])<1e-8
        out[n]=tuple(b['speedup'] for b in builds)
    return out


def main():
    old=read(HERE/'handover.json')
    first,retest,contrast=[read(DATA/('infer-'+k+'.json')) for k in ('late','retest','contrast')]
    for d in (first,retest,contrast):
        assert all(d['jars'][k]==old['jars'][k] for k in VERSIONS)
    x,y=measured(old),measured(first)
    assert len(x)==105 and len(y)==61 and not x.keys()&y.keys()
    pooled={**x,**y}
    again=measured(retest)
    assert len(again)==33
    assert {n for n,p in pooled.items() if min(gap(p,t) for t in TARGETS)<=1.10}<=again.keys()
    for n,c in retest['cases'].items():
        a=(old if n in x else first)['cases'][n]
        assert all(a[k]==c[k] for k in ('inputs','answers','source_sha256'))
        assert all(a['builds'][k]['ir_sha256']==c['builds'][k]['ir_sha256'] for k in VERSIONS)
    with (HERE/'two_versions.csv').open('w',encoding='utf-8-sig',newline='') as f:
        w=csv.writer(f,lineterminator='\n')
        w.writerow(['item','program','old_or_new','handover_S','AC_S','distance','repeat_handover_S','repeat_AC_S','worst_distance'])
        for i,t in enumerate(TARGETS,1):
            best=sorted((gap(v,t),n,v) for n,v in pooled.items())
            for distance,n,p in best:
                row=[f'B{i:02d}',n,'old' if n in x else 'new',*[round(z,5) for z in p],round(distance,5)]
                if n in again:
                    row.extend(round(z,5) for z in (*again[n],max(distance,gap(again[n],t))))
                else:
                    row+=['','','']
                w.writerow(row)
            stable=sorted((max(gap(pooled[n],t),gap(p,t)),n) for n,p in again.items())
            print('B0'+str(i),'within 1.10 in first round',sum(v[0]<=1.10 for v in best),
                  'within 1.10 twice',[n for v,n in stable if v<=1.10],
                  'within 1.15 twice',[n for v,n in stable if v<=1.15])
    options=read(DATA/'infer-options.json')
    assert options['jar']==old['jars']['peer']
    for n,c in options['cases'].items():
        assert c['builds']['full']['ir_sha256']==retest['cases'][n]['builds']['peer']['ir_sha256']
        print(n,{k:round(b['speedup'],4) for k,b in c['builds'].items()})
    for name,pair in measured(contrast).items():
        print(name,*[round(s,4) for s in pair])


if __name__=='__main__':
    main()
