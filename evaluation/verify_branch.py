"""Regenerate Branch40 or Stream40 timing tables and validate input identity and compiler provenance."""
import argparse
import csv
import hashlib
import json
import statistics as st
from pathlib import Path
from fixed29 import fixed29, B04, NAMES, ROOT
from verify_flow import audit, source, EXTRA, check_report

DATA=ROOT/'measurements'



def load(tag, name='branch'):
    return json.loads((DATA/(name+'-'+tag+'.json')).read_bytes())


def score(row,k):
    return row['builds'][k]['speedup']


def matched(cases):
    for family,count in [('merge',4),('cut',3),('rows',3)]:
        members=[c for n,c in cases.items() if c['group']=='b04' and n.startswith(family+'_')]
        assert len(members)==count
        for c in members:
            assert c['inputs']==members[0]['inputs'] and c['answers']==members[0]['answers']
            assert not c['ubsan_failures'] and len(c['inputs'])==10


def stats(names,cases,objects,keys):
    candidate=keys[-1]
    geo={k:st.geometric_mean(score(cases[n],k) for n in names) for k in keys}
    different=[n for n in names if not objects[n]['same_object']]
    relative=[score(cases[n],candidate)/score(cases[n],'guard40') if n in different else 1.0 for n in names]
    return dict(n=len(names),geomean=geo,change_vs_guard=geo[candidate]/geo['guard40']-1,
                change_vs_ac=geo[candidate]/geo['balanced']-1,changed=len(different),
                neutral_equal_objects=st.geometric_mean(relative)-1,median=st.median(relative)-1,
                below_1_5={k:sum(score(cases[n],k)<1.5 for n in names) for k in keys})


def table(output,names,cases,objects,redo,weak,keys):
    candidate=keys[-1]
    label=candidate[:-2]
    with (output/'comparison.csv').open('w',encoding='utf-8-sig',newline='') as f:
        w=csv.writer(f,lineterminator='\n')
        w.writerow(['case','suite','fixed29','B04_proxy','object_changed','C_ms','guard_ms',label+'_ms',
                    'balanced_S','guard_S',label+'_S','change_vs_guard_pct',label+'_cv_pct',
                    'repeat_guard_S','repeat_'+label+'_S','repeat_change_pct'])
        for n in names:
            c=cases[n]
            a,b,g=[score(c,k) for k in keys]
            ref=st.mean(t[0] for t in c['builds'][candidate]['cpu_us_c_spl'])/1000
            extra=['']*3
            if n in redo:
                x,y=[score(redo[n],k) for k in keys[1:]]
                extra=[round(x,5),round(y,5),round((y/x-1)*100,3)]
            w.writerow([n,c['group'],int(n in weak),int(n in B04),int(not objects[n]['same_object']),
                        *[round(x,5) for x in (ref,ref/b,ref/g,a,b,g)],round((g/b-1)*100,3),
                        round(c['builds'][candidate]['cv_percent_c_spl'][1],3),*extra])


def distributions(output,rows,keys):
    candidate=keys[-1]
    label=candidate[:-2]
    reference={}
    with (output/'distributions.csv').open('w',encoding='utf-8-sig',newline='') as f:
        w=csv.writer(f,lineterminator='\n')
        w.writerow(['case','input','guard_S',label+'_S','change_pct','guard_ms',label+'_ms',label+'_cv_pct'])
        for r in rows.values():
            x=r['inputs'][0].strip()
            name=r['program']
            key=(name.split('_')[0],x)
            assert reference.setdefault(key,r['answers'])==r['answers']
            a,b=[score(r,k) for k in keys[1:]]
            ms=[st.mean(t[1] for t in r['builds'][k]['cpu_us_c_spl'])/1000 for k in keys[1:]]
            w.writerow([name,x,round(a,5),round(b,5),round((b/a-1)*100,3),
                        *[round(x,5) for x in ms],round(r['builds'][candidate]['cv_percent_c_spl'][1],3)])


def main():
    ap=argparse.ArgumentParser(description=__doc__)
    ap.add_argument('output',type=Path)
    ap.add_argument('--stream',action='store_true',help='verify the second, split-edge candidate')
    args=ap.parse_args()
    name='stream' if args.stream else 'branch'
    candidate=name+'40'
    keys=('balanced','guard40',candidate)
    out=args.output
    out.mkdir(parents=True,exist_ok=True)
    data=load('main',name)
    objs=load('objects',name)
    repeat=load('repeat',name)
    dist=load('distribution',name)
    check_report(DATA/(name+'-main.json'))
    cases=data['cases']
    old=json.loads((DATA/'guard-main.json').read_bytes())['cases']
    weak=fixed29()
    assert len(cases)==183 and objs.keys()==cases.keys()
    assert data['rounds']==dist['rounds']==10 and repeat['rounds']==16
    assert len(dist['cases'])==38
    for report in (data,repeat,dist):
        audit(report,data)
    matched(cases)
    timed=[]
    for n,c in cases.items():
        assert hashlib.sha256(source(n,c['group']).read_bytes()).hexdigest()==c['source_sha256'],n
        if c['group']!='b04':
            assert all(c[k]==old[n][k] for k in ('inputs','answers','source_sha256','ubsan_failures')),n
            for k in keys[:2]:
                assert c['builds'][k]['ir_sha256']==old[n]['builds'][k]['ir_sha256'],n
        if 'speedup' in c['builds'][candidate]:
            timed.append(n)
        eq=c['builds']['guard40']['ir_sha256']==c['builds'][candidate]['ir_sha256']
        assert eq==objs[n]['same_ir']
        if not eq:
            assert objs[n]['same_object']==(objs[n]['guard40']['object']==objs[n][candidate]['object'])
    assert len(timed)==164
    for n,builds in load('x86',name).items():
        for k,r in builds.items():
            assert r['ir_sha256']==cases[n]['builds'][k]['ir_sha256']
    checks={}
    for key in ('adaptive','exit','history','zen','boundary'):
        d=load(key,name)
        assert d['jar']==data['jars'][candidate]
        assert all(set(r['modes'])=={'native','portable'} for r in d['cases'].values())
        checks[key]=sum(r['rows'] for r in d['cases'].values())
    expected=set(B04)
    for n in timed:
        c=cases[n]
        if not objs[n]['same_object'] and (n in weak or n=='ragged_sum' or c['group']=='b04'
                or score(c,candidate)<0.95*score(c,'guard40')):
            expected.add(n)
    assert expected==set(repeat['cases'])
    all90=[n for n in timed if cases[n]['group'] not in EXTRA|{'b04'}]
    assert len(all90)==90
    groups={'fixed29':weak,'weak40':NAMES,'other11':[n for n in NAMES if n not in weak],
            'original90':all90,'other50':[n for n in all90 if n not in NAMES],
            'B04_prior':B04,'b04':[n for n in timed if cases[n]['group']=='b04']}
    for g in sorted(EXTRA):
        groups[g]=[n for n in timed if cases[n]['group']==g]
    for family in ('merge','cut','rows'):
        groups[family]=[n for n in groups['b04'] if n.startswith(family+'_')]
    summary={g:stats(ns,cases,objs,keys) for g,ns in groups.items()}
    for g,r in summary.items():
        print(g,r['n'],*[round(s,4) for s in r['geomean'].values()],r['changed'],
              round(100*r['change_vs_guard'],2),round(100*r['change_vs_ac'],2),list(r['below_1_5'].values()))
    result=dict(programs=len(cases),inputs=sum(len(c['inputs']) for c in cases.values()),timed=len(timed),
                checks_per_mode=checks,retested=len(expected),probes=len(dist['cases']),groups=summary)
    ordered=weak+[n for n in NAMES if n not in weak]+[n for n in timed if n not in NAMES]
    table(out,ordered,cases,objs,repeat['cases'],weak,keys)
    distributions(out,dist['cases'],keys)
    (out/'summary.json').write_bytes((json.dumps(result,indent=2)+'\n').encode())


if __name__=='__main__':
    main()
