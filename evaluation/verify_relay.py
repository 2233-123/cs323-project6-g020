"""Audit Relay40, reproduce the group means and compare only jointly valid binaries."""
from pathlib import Path
import csv
import json
import hashlib
import statistics as st
import argparse
from fixed29 import fixed29, NAMES, B04, ROOT
from verify_flow import source, EXTRA
from verify_branch import matched
from check_variants import check_report

DATA=ROOT/'measurements'
KEYS=('stream40','fusion40','relay40')
FOCUS='window_product heap_sort sieve distance_field sparse_vote fsm'.split()


def read(name):
    return json.loads((DATA/('relay-'+name+'.json')).read_bytes())


def speed(c,k):
    return c['builds'][k]['speedup']


def verify(d,master):
    for k,v in d['jars'].items():
        assert master['jars'][k]==v,k
    for name,c in d['cases'].items():
        n=c.get('program',name)
        ref=master['cases'].get(n,c)
        if 'program' not in c:
            assert len(c['inputs'])==len(c['answers'])
            assert all(c[x]==ref[x] for x in ('inputs','answers','source_sha256','ubsan_failures'))
            assert hashlib.sha256(source(n,c['group']).read_bytes()).hexdigest()==c['source_sha256'],n
        else:
            assert c['source_sha256']==ref['source_sha256']
        c_times=None
        for k,b in c['builds'].items():
            if b['errors']:
                assert k=='fusion40' and not b.get('speedup'),(name,k)
                continue
            assert b['ir_sha256']==ref['builds'][k]['ir_sha256'],(name,k)
            if not b.get('speedup'):
                assert d['rounds']==0 or c['ubsan_failures'] or 'correctness' in c['group']
                continue
            assert not c.get('ubsan_failures')
            r,t=zip(*b['cpu_us_c_spl'])
            assert len(r)==d['rounds']==len(t)
            assert c_times is None or c_times==r
            c_times=r
            assert abs(st.mean(r)/st.mean(t)-b['speedup'])<1e-8


def group(names,cases,objects):
    available=[n for n in names if all(cases[n]['builds'][k].get('speedup') for k in KEYS)]
    if not available:
        return {}
    geo={k:st.geometric_mean(speed(cases[n],k) for n in available) for k in KEYS}
    med={k:st.geometric_mean(st.median(t[1] for t in cases[n]['builds'][k]['cpu_us_c_spl'])
                             for n in available) for k in KEYS}
    pair=[speed(cases[n],'relay40')/speed(cases[n],'stream40') for n in names]
    return dict(common=len(available),size=len(names),geomean=geo,
                vs_stream=geo['relay40']/geo['stream40']-1,vs_fusion=geo['relay40']/geo['fusion40']-1,
                median_times_vs_stream=med['stream40']/med['relay40']-1,
                median_times_vs_fusion=med['fusion40']/med['relay40']-1,
                all_vs_stream=st.geometric_mean(pair)-1,
                changed=sum(not objects[n]['same_object'] for n in names) if objects else None,
                wins_vs_fusion=sum(speed(cases[n],'relay40')>speed(cases[n],'fusion40') for n in available),
                below_1_5={k:sum(speed(cases[n],k)<1.5 for n in available) for k in KEYS})


def detail(path,names,cases,objects,repeat):
    with path.open('w',encoding='utf-8-sig',newline='') as f:
        w=csv.writer(f,lineterminator='\n')
        w.writerow(['program','group','fixed29','prior_lead_10pct','object_changed','C_ms',
                    'Stream40','Fusion40','Relay40','vs_Stream_pct','vs_Fusion_pct','Relay_cv_pct',
                    'repeat_Stream','repeat_Fusion','repeat_Relay'])
        for n in names:
            c=cases[n]
            builds=c['builds']
            s,t=speed(c,'stream40'),speed(c,'relay40')
            peer=builds['fusion40'].get('speedup')
            ref=st.mean(r[0] for r in builds['relay40']['cpu_us_c_spl'])/1000
            extra=[round(repeat[n]['builds'][k]['speedup'],5) if repeat[n]['builds'][k].get('speedup') else 'FAIL'
                   for k in KEYS] if n in repeat else ['']*3
            w.writerow([n,c['group'],int(n in fixed29_names),int(n in FOCUS),
                        int(not objects[n]['same_object']) if objects else '',round(ref,5),
                        round(s,5),round(peer,5) if peer else 'FAIL',round(t,5),round(100*(t/s-1),3),
                        round(100*(t/peer-1),3) if peer else '',round(builds['relay40']['cv_percent_c_spl'][1],3),*extra])


fixed29_names=fixed29()


def release(out,base,holdout,measurements):
    # The first timing run used the pre-FSM build. The only changed IR has a new independent retest.
    check=json.loads((DATA/'mix-decision-all.json').read_bytes())
    timed=read('final')
    before={**base['cases'],**holdout['cases']}
    assert check['cases'].keys()==before.keys() and len(before)==189
    jar=check['jars']['decision']
    assert timed['jars']==dict(stream40=base['jars']['stream40'],fusion40=base['jars']['fusion40'],decision=jar)
    assert timed['rounds']==12 and len(timed['cases'])==43
    verify(check,check)
    verify(timed,timed)
    changed=[]
    for n,c in check['cases'].items():
        previous=before[n]
        assert all(c[x]==previous[x] for x in ('inputs','answers','source_sha256','ubsan_failures'))
        h=c['builds']['decision']['ir_sha256']
        if h!=previous['builds']['relay40']['ir_sha256']:
            changed.append(n)
        if n in timed['cases']:
            r=timed['cases'][n]
            assert r['builds']['decision']['ir_sha256']==h
            assert all(r[x]==c[x] for x in ('inputs','answers','source_sha256'))
            for k in KEYS[:2]:
                assert r['builds'][k]['ir_sha256']==previous['builds'][k]['ir_sha256']
    assert changed==['fsm']
    groups={'focus6':FOCUS,'fixed29':fixed29_names,'B04_prior':B04,'B03_prior':['life','coin_change']}
    for family in ('signal','lag'):
        groups[family]=[n for n in timed['cases'] if n.startswith(family+'_')]
    assert set(timed['cases'])==set().union(*groups.values())
    normalized={}
    for n,r in timed['cases'].items():
        builds=dict(r['builds'])
        builds['relay40']=builds.pop('decision')
        normalized[n]=dict(r,builds=builds)
    stats={name:group(ns,normalized,None) for name,ns in groups.items()}
    for name,g in stats.items():
        print('release',name,g['common'],*[round(v,4) for v in g['geomean'].values()],
              round(100*g['vs_stream'],2),round(100*g['vs_fusion'],2))
    # If no machine-code comparison was run on a new IR, don't claim a comparison.
    detail(out/'final.csv',list(normalized),normalized,None,{})
    checks=read('final-tests')
    extra=read('final-extra')
    assert jar==checks['jar']==extra['jar']
    for c in checks['cases'].values():
        for mode in ('native','portable'):
            assert c['modes'][mode]['passed']==c['rows'] and not c['modes'][mode]['errors']
    assert all(set(r['modes'])=={'native','portable'} for r in extra['cases'].values())
    for prog in ('merge_sort','segment_filter','shift_match'):
        assert prog in measurements
    counts=[sum(c['rows'] for c in d['cases'].values()) for d in (checks,extra)]
    assert counts==[14548,2903]
    return dict(groups=stats,programs=len(before),changed=changed,jar=jar,
                inputs=sum(len(c['inputs']) for c in before.values()),checks_per_mode=counts)


def main():
    ap=argparse.ArgumentParser(description=__doc__)
    ap.add_argument('output',type=Path)
    args=ap.parse_args()
    out=args.output
    out.mkdir(parents=True,exist_ok=True)
    base=read('main')
    obj=read('objects')
    fresh=read('fresh')
    retest=read('confirm')
    dist=read('b04')
    old=json.loads((DATA/'fusion-g020.json').read_bytes())
    cases=base['cases']
    assert len(cases)==183 and cases.keys()==old['cases'].keys()==obj.keys()
    check_report(DATA/'relay-main.json')
    matched(cases)
    for d in (base,fresh,retest,dist):
        verify(d,base)
    assert len(dist['cases'])==38 and len(fresh['cases'])==6
    assert set(FOCUS)=={n for n in fixed29_names if speed(old['cases'][n],'fusion40')>
                        1.10*speed(old['cases'][n],'stream40')}
    for n,c in cases.items():
        previous=old['cases'][n]
        assert all(c[k]==previous[k] for k in ('source_sha256','inputs','answers','ubsan_failures'))
        for k in KEYS[:2]:
            assert c['builds'][k].get('ir_sha256')==previous['builds'][k].get('ir_sha256'),(n,k)
        same=c['builds']['stream40']['ir_sha256']==c['builds']['relay40']['ir_sha256']
        assert same==obj[n]['same_ir']
        if not same:
            assert obj[n]['same_object']==(obj[n]['stream40']['object']==obj[n]['relay40']['object'])
    for n,pair in read('x86').items():
        for k,x in pair.items():
            assert x['ir_sha256']==cases[n]['builds'][k]['ir_sha256']
    timed=[n for n,c in cases.items() if 'speedup' in c['builds']['relay40']]
    old90=[n for n in timed if cases[n]['group'] not in EXTRA|{'b04'}]
    assert len(timed)==164 and len(old90)==90
    comparable=[n for n in timed if 'speedup' in cases[n]['builds']['fusion40']]
    groups={'original90':old90,'common122':old90+[n for n in timed if cases[n]['group'] in ('general40','patterns','variants')],
            'fixed29':fixed29_names,'focus6':FOCUS,'weak40':NAMES,'others50':[n for n in old90 if n not in NAMES],
            'B04_prior':B04,'B03_prior':['life','coin_change'],'all_common':comparable}
    for g in sorted(EXTRA|{'b04'}):
        groups[g]=[n for n in timed if cases[n]['group']==g]
    for family in ('signal','lag','lookup','energy','match'):
        groups[family]=[n for n in groups['variants'] if n.startswith(family+'_')]
    stats={n:group(ns,cases,obj) for n,ns in groups.items()}
    stats['fresh6']=group(list(fresh['cases']),fresh['cases'],None)
    for name,g in stats.items():
        print(name,g['common'],*[round(v,4) for v in g['geomean'].values()],round(100*g['vs_stream'],2),
              round(100*g['vs_fusion'],2),g['changed'])
    regular=read('functional')
    extra=read('extra')
    assert regular['jar']==extra['jar']==base['jars']['relay40']
    for x in regular['cases'].values():
        for mode in ('native','portable'):
            state=x['modes'][mode]
            assert state['passed']==x['rows'] and not state['errors']
    assert all(set(x['modes'])=={'native','portable'} for x in extra['cases'].values())
    result=dict(groups=stats,checked=len(cases),inputs=sum(len(c['inputs']) for c in cases.values()),
        common=len(comparable),pair_all=st.geometric_mean(speed(cases[n],'relay40')/speed(cases[n],'stream40') for n in timed)-1,
        retested=len(retest['cases']),fresh_inputs=sum(len(c['inputs']) for c in fresh['cases'].values()),
        checks_per_mode=[sum(x['rows'] for x in d['cases'].values()) for d in (regular,extra)])
    result['release']=release(out,base,fresh,cases)
    names=FOCUS+[n for n in fixed29_names if n not in FOCUS]+[n for n in timed if n not in fixed29_names]
    detail(out/'comparison.csv',names,cases,obj,retest['cases'])
    detail(out/'fresh.csv',list(fresh['cases']),fresh['cases'],None,{})
    with (out/'b04.csv').open('w',encoding='utf-8-sig',newline='') as f:
        w=csv.writer(f,lineterminator='\n')
        w.writerow(['program','input','stream40','relay40','vs_stream_pct','same_ir'])
        for c in dist['cases'].values():
            s,t=speed(c,'stream40'),speed(c,'relay40')
            w.writerow([c['program'],c['inputs'][0].strip(),round(s,5),round(t,5),round(100*(t/s-1),2),
                        int(c['builds']['stream40']['ir_sha256']==c['builds']['relay40']['ir_sha256'])])
    (out/'summary.json').write_bytes((json.dumps(result,indent=2)+'\n').encode())


if __name__=='__main__':
    main()
