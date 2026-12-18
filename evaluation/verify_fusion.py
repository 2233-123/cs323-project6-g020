"""Recalculate the Fusion40 review on common programs with identical inputs and shared C times."""
import argparse
import csv
import hashlib
import json
from pathlib import Path
import statistics as st
from fixed29 import fixed29,B04,NAMES,ROOT
from verify_flow import source,EXTRA

DATA=ROOT/'measurements'
KEYS=('combined','guard40','stream40','fusion40')


def read(tag):
    return json.loads((DATA/('fusion-'+tag+'.json')).read_bytes())


def main():
    ap=argparse.ArgumentParser(description=__doc__)
    ap.add_argument('output',type=Path)
    args=ap.parse_args()
    args.output.mkdir(parents=True,exist_ok=True)
    original=read('g020')
    patched=read('patched')
    reference=json.loads((DATA/'stream-main.json').read_bytes())['cases']
    rows=original['cases']
    assert reference.keys()==rows.keys()==patched['cases'].keys()
    assert list(original['jars'])==list(KEYS)
    groups={}
    errors={}
    timed=[]
    for n,c in rows.items():
        assert c['source_sha256']==hashlib.sha256(source(n,c['group']).read_bytes()).hexdigest()
        for d in (reference[n],patched['cases'][n]):
            for k in ('inputs','answers','source_sha256','ubsan_failures'):
                assert c[k]==d[k],(n,k)
        for k in ('guard40','stream40'):
            assert c['builds'][k]['ir_sha256']==reference[n]['builds'][k]['ir_sha256']
        patch=patched['cases'][n]['builds']['fusionTest']
        if patch['errors']:
            errors.setdefault('fusionTest',[]).append(n)
        for k,b in c['builds'].items():
            if b['errors']:
                errors.setdefault(k,[]).append(n)
        if not all('speedup' in b for b in c['builds'].values()):
            assert any(b['errors'] for b in c['builds'].values()) or c['ubsan_failures'] or 'correctness' in c['group']
            continue
        assert not c['ubsan_failures']
        ref=None
        for b in c['builds'].values():
            assert not b['errors']
            x,y=zip(*b['cpu_us_c_spl'])
            assert len(x)==original['rounds'] and (ref is None or ref==x)
            assert abs(st.mean(x)/st.mean(y)-b['speedup'])<1e-8
            ref=x
        timed.append(n)
    def scores(n):
        return [rows[n]['builds'][k]['speedup'] for k in KEYS]
    base=[n for n in timed if rows[n]['group'] not in EXTRA|{'b04'}]
    common=base+[n for n in timed if rows[n]['group'] in ('general40','patterns','variants')]
    assert len(base)==90 and len(common)==122
    subsets={'common122':common,'original90':base,'weak40':NAMES,'fixed29':fixed29(),'B04':B04,'all_valid':timed}
    for group in sorted(EXTRA|{'b04'}):
        subsets[group]=[n for n in timed if rows[n]['group']==group]
    for family in ('signal','lookup','lag','match','energy'):
        subsets[family]=[n for n in timed if rows[n]['group']=='variants' and n.startswith(family+'_')]
    for name,ns in subsets.items():
        s=[scores(n) for n in ns]
        geo=[st.geometric_mean(v) for v in zip(*s)]
        groups[name]=dict(n=len(ns),means=dict(zip(KEYS,geo)),ratio_vs_combined=geo[3]/geo[0],
            ratio_vs_stream=geo[3]/geo[2],wins_vs_stream=sum(r[3]>r[2] for r in s),
            below_one=dict(zip(KEYS,[sum(x<1 for x in col) for col in zip(*s)])))
        print(name,len(ns),*[round(v,4) for v in geo],round((geo[3]/geo[2]-1)*100,2))
    checks={}
    for tag,compiler,mainset in [('functional','fusion40',original),('patched-functional','fusionTest',patched)]:
        check=read(tag)
        assert check['jar']==mainset['jars'][compiler]
        tests=check['cases']
        per_mode={}
        for mode in ('native','portable'):
            missed={n:r['rows']-r['modes'][mode]['passed'] for n,r in tests.items() if r['modes'][mode]['errors']}
            if mode=='portable':
                assert not any(r['modes'][mode].get('avx2') for r in tests.values())
            per_mode[mode]=dict(total=sum(r['rows'] for r in tests.values()),
                passed=sum(r['modes'][mode]['passed'] for r in tests.values()),failed=missed)
        checks[compiler]=per_mode
    for k,r in read('markers')['tests'].items():
        assert hashlib.sha256((ROOT/'evaluation'/(k+'.py')).read_bytes()).hexdigest()==r['script_sha256']
    probe=read('probes')
    assert probe['jar']==original['jars']['fusion40']
    for n,c in probe['cases'].items():
        assert all(c[k]==rows[n][k] for k in ('source_sha256','inputs','answers'))
        for b in c['builds'].values():
            assert not b['errors']
            x,y=zip(*b['cpu_us_c_spl'])
            assert len(x)==probe['rounds'] and abs(st.mean(x)/st.mean(y)-b['speedup'])<1e-8
    print(errors,checks)
    with (args.output/'comparison.csv').open('w',encoding='utf-8-sig',newline='') as f:
        w=csv.writer(f,lineterminator='\n')
        w.writerow(['case','suite','common122','fixed29','status',*KEYS,'fusion_vs_stream_pct','fusion_cv_pct'])
        for n,c in rows.items():
            s=scores(n) if n in timed else []
            status='timed' if s else 'compile_or_output_error' if any(b['errors'] for b in c['builds'].values()) else 'C_UB' if c['ubsan_failures'] else 'check_only'
            w.writerow([n,c['group'],int(n in common),int(n in subsets['fixed29']),status]+(
                [round(a,5) for a in s]+[round((s[3]/s[2]-1)*100,3),round(c['builds']['fusion40']['cv_percent_c_spl'][1],3)] if s else ['']*6))
    summary=dict(tested=len(rows),timed=len(timed),errors=errors,checks=checks,groups=groups)
    (args.output/'summary.json').write_bytes((json.dumps(summary,indent=2)+'\n').encode())


if __name__=='__main__':
    main()
