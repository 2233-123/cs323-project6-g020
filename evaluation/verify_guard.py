"""Compare the final candidate to the historical 40 cases and verify all measured IR."""
import argparse
import csv
import hashlib
import json
from pathlib import Path
import statistics as st
from verify_flow import DATA, EXTRA, audit, source, check_report, fixed, GROUPS, NAMES


def read(name):
    return json.loads((DATA/('guard-'+name+'.json')).read_bytes())


def compare_hypotheses(cases, output):
    """Use the prior 1.15 cutoff unchanged. Include the closest miss when nothing qualifies."""
    prior=json.loads((DATA/'hypotheses/handover.json').read_bytes())['cases']
    with (DATA/'hypotheses/candidates.csv').open(encoding='utf-8-sig') as f:
        rows=list(csv.reader(f))[1:]
    with (output/'hypotheses.csv').open('w',encoding='utf-8-sig',newline='') as f:
        w=csv.writer(f,lineterminator='\n')
        w.writerow(['target','proxy','prior_distance','within_1.15','balanced','aligned40','guard40','gain_vs_AC_pct','gain_vs_aligned_pct'])
        for task in ('B01','B02','B03','B04','B05'):
            matches=sorted([r for r in rows if r[0]=='peer' and r[1]==task],key=lambda r:float(r[8]))
            for r in [r for r in matches if float(r[8])<=1.15] or matches[:1]:
                n=r[2]
                assert all(prior[n][k]==cases[n][k] for k in ('inputs','answers','source_sha256'))
                scores=[cases[n]['builds'][k]['speedup'] for k in ('balanced','aligned40','guard40')]
                w.writerow([task,n,r[8],int(float(r[8])<=1.15),*[round(x,5) for x in scores],
                            round((scores[2]/scores[0]-1)*100,2),round((scores[2]/scores[1]-1)*100,2)])


def main():
    ap=argparse.ArgumentParser(description=__doc__)
    ap.add_argument('output',type=Path)
    args=ap.parse_args()
    args.output.mkdir(parents=True,exist_ok=True)
    main=read('main')
    obj=read('objects')
    first=json.loads((DATA/'flow-main.json').read_bytes())['cases']
    check_report(DATA/'guard-main.json')
    cases=main['cases']
    history=fixed()
    assert set(history)==set(NAMES)
    assert len(cases)==173 and first.keys()==cases.keys()==obj.keys()
    audit(main,main)
    repeat=read('repeat')
    audit(repeat,main)
    assert repeat['rounds']==16 and len(repeat['cases'])==14
    compare_hypotheses(cases,args.output)
    checks={}
    for suite in ['boundary','adaptive','zen','history']:
        data=read(suite)
        assert data['jar']==main['jars']['guard40']
        assert all(set(r['modes'])=={'native','portable'} for r in data['cases'].values())
        checks[suite]=sum(r['rows'] for r in data['cases'].values())
    timed=[]
    diff=[]
    keys=['balanced','aligned40','guard40']
    for name,c in cases.items():
        old=first[name]
        assert all(c[k]==old[k] for k in ('source_sha256','inputs','answers','ubsan_failures')),name
        assert c['source_sha256']==hashlib.sha256(source(name,c['group']).read_bytes()).hexdigest(),name
        if name in history:
            assert all(c[k]==history[name][k] for k in ('source_sha256','inputs','answers')),name
        b=c['builds']
        for k in keys[:2]:
            assert b[k]['ir_sha256']==old['builds'][k]['ir_sha256'],name
        if b['guard40']['ir_sha256']!=old['builds']['flow40']['ir_sha256']:
            diff.append(name)
        if 'speedup' in b['guard40']:
            timed.append(name)
        eq=b['guard40']['ir_sha256']==b['aligned40']['ir_sha256']
        assert eq==obj[name]['same_ir']
        if not eq:
            assert obj[name]['same_object']==(obj[name]['guard40']['object']==obj[name]['aligned40']['object'])
    assert len(timed)==154
    old90=[n for n in timed if cases[n]['group'] not in EXTRA]
    assert len(old90)==90
    groups={'weak40':NAMES,**{k:v.split() for k,v in GROUPS.items()},'original90':old90,
            'remaining50':[n for n in old90 if n not in history]}
    for g in sorted(EXTRA):
        groups[g]=[n for n in timed if cases[n]['group']==g]
    summary={}
    for g,ns in groups.items():
        geo={k:st.geometric_mean(cases[n]['builds'][k]['speedup'] for n in ns) for k in keys}
        ratios=[cases[n]['builds']['guard40']['speedup']/cases[n]['builds']['aligned40']['speedup']
                if not obj[n]['same_object'] else 1 for n in ns]
        below={k:sum(cases[n]['builds'][k]['speedup']<1.5 for n in ns) for k in keys}
        summary[g]=dict(n=len(ns),geomean=geo,change_vs_aligned=geo['guard40']/geo['aligned40']-1,
            change_vs_ac=geo['guard40']/geo['balanced']-1,changed=sum(not obj[n]['same_object'] for n in ns),
            change_fixing_equal_objects=st.geometric_mean(ratios)-1,median=st.median(ratios)-1,below_1_5=below)
        print(g,len(ns),*[round(geo[k],4) for k in keys],summary[g]['changed'],
              round(100*summary[g]['change_vs_aligned'],2),round(100*summary[g]['change_vs_ac'],2),list(below.values()))
    mapped={n:g for g,ns in GROUPS.items() for n in ns.split()}
    with (args.output/'comparison.csv').open('w',encoding='utf-8-sig',newline='') as f:
        w=csv.writer(f,lineterminator='\n')
        w.writerow(['program','suite','weak_group','historical_S','object_changed','same_ir_as_flow40',
                    *[k+'_S' for k in keys],'gain_vs_aligned_pct','C_ms','aligned_ms','guard_ms','guard_cv_pct'])
        for n in NAMES+[n for n in timed if n not in history]:
            c=cases[n]
            builds=c['builds']
            s=[builds[k]['speedup'] for k in keys]
            ref=st.mean(x[0] for x in builds['guard40']['cpu_us_c_spl'])/1000
            ms=[st.mean(x[1] for x in builds[k]['cpu_us_c_spl'])/1000 for k in keys[1:]]
            w.writerow([n,c['group'],mapped.get(n,''),round(history[n]['builds']['balanced']['speedup'],5)
                        if n in history else '',int(not obj[n]['same_object']),int(n not in diff),
                        *[round(x,5) for x in s],round(100*(s[-1]/s[-2]-1),3),round(ref,5),
                        *[round(x,5) for x in ms],round(builds['guard40']['cv_percent_c_spl'][1],3)])
    out=dict(programs=len(cases),inputs=sum(len(v['inputs']) for v in cases.values()),timed=len(timed),repeat=len(repeat['cases']),
             checks_per_mode=checks,changed_ir_vs_flow40=diff,groups=summary)
    print('Changed IR from Flow40',diff)
    (args.output/'summary.json').write_bytes((json.dumps(out,indent=2)+'\n').encode())


if __name__=='__main__':
    main()
