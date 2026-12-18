"""Recompute the Flow40 tables from archived CPU timings. No LLVM installation required."""
import argparse
import csv
import hashlib
import json
import statistics as st
from pathlib import Path
from weak40 import fixed, GROUPS, NAMES
from check_variants import check_report

ROOT = Path(__file__).resolve().parent.parent
DATA = ROOT/'measurements'
KEYS = ('balanced','aligned40','flow40')
EXTRA = {'team_macro','general40','patterns','variants','transfer40','fresh40','flowtests'}


def read(name):
    return json.loads((DATA/('flow-'+name+'.json')).read_bytes())


def source(name, group):
    if group.startswith('team_'):
        root=ROOT if (ROOT/'peer').is_dir() else ROOT/'cs323-project6-g020'
        return root/'peer'/'bench'/'suites'/group[5:]/(name+'.spl')
    path = ROOT/'evaluation'/('' if group=='original' else group)/(name+'.spl')
    if group=='micro' and not path.exists():
        return ROOT/'testfile'/'shapes'/path.name
    return path


def audit(data, primary):
    for k,h in data['jars'].items():
        assert primary['jars'][k]==h,k
    for label,c in data['cases'].items():
        name=c.get('program',label)
        master=primary['cases'][name]
        assert c['source_sha256']==master['source_sha256']
        assert len(c['inputs'])==len(c['answers'])
        if 'program' not in c:
            assert (c['inputs'],c['answers'])==(master['inputs'],master['answers'])
        ref=None
        for k,b in c['builds'].items():
            assert not b['errors'] and b['ir_sha256']==master['builds'][k]['ir_sha256'],label
            if 'speedup' not in b:
                assert c['ubsan_failures'] or 'correctness' in c['group']
                continue
            assert not c.get('ubsan_failures')
            x,y=zip(*b['cpu_us_c_spl'])
            assert len(x)==len(y)==data['rounds'] and (ref is None or ref==x)
            assert abs(st.mean(x)/st.mean(y)-b['speedup'])<1e-8
            ref=x


def summarize(names, cases, objects):
    rows=[cases[n]['builds'] for n in names]
    s={k:st.geometric_mean(r[k]['speedup'] for r in rows) for k in KEYS}
    moved=[n for n in names if not objects[n]['same_object']]
    ratios=[cases[n]['builds']['flow40']['speedup']/cases[n]['builds']['aligned40']['speedup']
            if n in moved else 1.0 for n in names]
    return dict(n=len(names),geomean=s,change_vs_aligned=s['flow40']/s['aligned40']-1,
                change_vs_balanced=s['flow40']/s['balanced']-1,changed=len(moved),
                change_fixing_equal_objects=st.geometric_mean(ratios)-1,
                median_gain=st.median(ratios)-1,below_1_5={k:sum(r[k]['speedup']<1.5 for r in rows) for k in KEYS})


def main():
    p=argparse.ArgumentParser(description=__doc__)
    p.add_argument('output',type=Path)
    args=p.parse_args()
    out=args.output
    out.mkdir(exist_ok=True,parents=True)
    data=read('main')
    cases=data['cases']
    objects=read('objects')
    different=read('inputs')
    repeat=read('repeat')
    history=fixed()
    assert len(cases)==173 and objects.keys()==cases.keys()
    check_report(DATA/'flow-main.json')
    for d in (data,repeat,different):
        audit(d,data)
    for n,variants in read('x86').items():
        for k,details in variants.items():
            assert details['ir_sha256']==cases[n]['builds'][k]['ir_sha256']
    assert set(NAMES)<=cases.keys()
    for n,c in cases.items():
        assert hashlib.sha256(source(n,c['group']).read_bytes()).hexdigest()==c['source_sha256'],n
        if n in history:
            old=history[n]
            assert all(c[k]==old[k] for k in ('inputs','answers','source_sha256'))
        if objects[n]['same_ir']:
            assert c['builds']['aligned40']['ir_sha256']==c['builds']['flow40']['ir_sha256']
    checked={}
    for check in ('zen','adaptive','history','boundary'):
        d=read(check)
        assert d['jar']==data['jars']['flow40']
        assert all(set(r['modes'])=={'native','portable'} for r in d['cases'].values())
        checked[check]=sum(r['rows'] for r in d['cases'].values())
    timed=[n for n,c in cases.items() if 'speedup' in c['builds']['flow40']]
    original=[n for n in timed if cases[n]['group'] not in EXTRA]
    assert len(original)==90 and len(timed)==154
    groups={'weak40':NAMES,**{g:ns.split() for g,ns in GROUPS.items()},'original90':original,
            'other50':[n for n in original if n not in history]}
    for g in sorted(EXTRA):
        groups[g]=[n for n in timed if cases[n]['group']==g]
    results={g:summarize(ns,cases,objects) for g,ns in groups.items()}
    names={n:g for g,ns in GROUPS.items() for n in ns.split()}
    flagged=[n for n,c in cases.items() if c['ubsan_failures']]
    assert len(flagged)==3
    selected={n for n in timed if cases[n]['group']=='flowtests' or (
        not objects[n]['same_object'] and (n in history or n in ('partial_picks','clipped_counts','row_prefix','match_dynamic')
        or cases[n]['builds']['flow40']['speedup'] < 0.95*cases[n]['builds']['aligned40']['speedup']))}
    assert selected==set(repeat['cases'])
    with (out/'comparison.csv').open('w',encoding='utf-8-sig',newline='') as f:
        w=csv.writer(f,lineterminator='\n')
        w.writerow(['program','original_group','weak40_group','oldAC_S','object_changed',
                    *[k+'_S' for k in KEYS], 'change_vs_aligned_pct','aligned_ms','flow_ms','flow_cv_pct',
                    'repeat_aligned_S','repeat_flow_S','repeat_change_pct'])
        for n in NAMES+[x for x in timed if x not in history]:
            c=cases[n]
            scores=[c['builds'][k]['speedup'] for k in KEYS]
            ms=[st.mean(t[1] for t in c['builds'][k]['cpu_us_c_spl'])/1000 for k in KEYS[1:]]
            extra=['']*3
            if n in selected:
                a,b=[repeat['cases'][n]['builds'][k]['speedup'] for k in KEYS[1:]]
                extra=[round(a,5),round(b,5),round(100*(b/a-1),3)]
            w.writerow([n,c['group'],names.get(n,''),round(history[n]['builds']['balanced']['speedup'],5)
                        if n in history else '',int(not objects[n]['same_object']),*[round(s,5) for s in scores],
                        round(100*(scores[2]/scores[1]-1),3),*[round(x,5) for x in ms],
                        round(c['builds']['flow40']['cv_percent_c_spl'][1],3),*extra])
    stats=dict(programs=len(cases),inputs=sum(len(c['inputs']) for c in cases.values()),
               timed=len(timed),excluded=flagged,checks_per_mode=checked,repeat=len(selected),
               input_probes=len(different['cases']),groups=results)
    (out/'summary.json').write_bytes((json.dumps(stats,indent=2)+'\n').encode())
    print('Verified',len(cases),'programs and',len(timed),'timings')
    for name,g in results.items():
        print(name,g['n'],*[round(g['geomean'][k],4) for k in KEYS],g['changed'],
              round(100*g['change_vs_aligned'],2),round(100*g['change_fixing_equal_objects'],2))


if __name__=='__main__':
    main()
