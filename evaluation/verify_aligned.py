"""Verify stored measurements and regenerate an auditable, per-program comparison."""
from pathlib import Path
import argparse
import csv
import hashlib
import json
import statistics as st
from check_variants import check_report

ROOT = Path(__file__).resolve().parent.parent
DATA = ROOT / "measurements"
KEYS = ("balanced","shape40","aligned40")
EXTRA = {"variants","general40","patterns","team_macro","fresh40","transfer40"}


def load(name):
    return json.loads((DATA / ("aligned-"+name+".json")).read_bytes())


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("output", type=Path, help="directory for the CSV and summary")
    args = parser.parse_args()
    args.output.mkdir(parents=True,exist_ok=True)
    data, fresh = load("main"), load("fresh")
    check_report(DATA / "aligned-main.json")
    assert data['jars'] == fresh['jars']
    jar = data['jars']['aligned40']
    checks = {}
    for name in ("checks","zen","replay"):
        test = load(name)
        assert test['jar']==jar
        assert all(set(c['modes'])=={'native','portable'} for c in test['cases'].values())
        checks[name] = sum(c['rows'] for c in test['cases'].values())
    cases = {**data['cases'],**fresh['cases']}
    objects = {**load('objects'),**load('fresh-objects')}
    assert len(cases)==165 and cases.keys()==objects.keys()
    groups = {}
    rows = []
    excluded = []
    for name,c in cases.items():
        group = c['group']
        path = ROOT / 'evaluation' / ('' if group=='original' else group) / (name+'.spl')
        if group.startswith('team_'):
            path = ROOT / 'peer' / 'bench' / 'suites' / group[5:] / (name+'.spl')
            if not path.exists():
                path = ROOT / 'cs323-project6-g020' / path.relative_to(ROOT)
        if group=='micro' and not path.exists():
            path = ROOT / 'testfile' / 'shapes' / (name+'.spl')
        assert hashlib.sha256(path.read_bytes()).hexdigest()==c['source_sha256'],name
        builds = [c['builds'][k] for k in KEYS]
        assert all(not b['errors'] for b in builds)
        assert len(c['inputs'])==len(c['answers'])
        if c['ubsan_failures']:
            excluded.append(name)
        changed = not objects[name]['same_object']
        if 'speedup' not in builds[-1]:
            assert c['ubsan_failures'] or 'correctness' in group
            continue
        assert not c['ubsan_failures']
        rounds = (fresh if group=='fresh40' else data)['rounds']
        times = [list(zip(*b['cpu_us_c_spl'])) for b in builds]
        for b, (ref,exe) in zip(builds,times):
            assert len(ref)==len(exe)==rounds and ref==times[0][0]
            assert abs(b['speedup'] - st.mean(ref)/st.mean(exe)) < 1e-8
        scores = [b['speedup'] for b in builds]
        groups.setdefault(group if group in EXTRA else 'original90',[]).append(name)
        if group not in EXTRA and group!='micro':
            groups.setdefault('nonmicro80',[]).append(name)
        if group=='variants':
            groups.setdefault(name.split('_')[0],[]).append(name)
        if group not in EXTRA and scores[0]<1.5:
            groups.setdefault("balanced_below_1.5",[]).append(name)
        rows.append([name,group,rounds,int(changed),round(st.mean(times[0][0])/1000,5),
                     *(round(st.mean(t[1])/1000,5) for t in times),
                     *(round(s,6) for s in scores),round((scores[-1]/scores[1]-1)*100,3),
                     round(builds[-1]['cv_percent_c_spl'][1],3)])
    result = dict(programs=len(cases),inputs=sum(len(c['inputs']) for c in cases.values()),
                  timed=len(rows),ubsan_excluded=excluded,checks_per_mode=checks,groups={})
    for g,names in groups.items():
        geo = [st.geometric_mean(cases[n]['builds'][k]['speedup'] for n in names) for k in KEYS]
        ratios = [1 if objects[n]['same_object'] else
                  cases[n]['builds']['aligned40']['speedup']/cases[n]['builds']['shape40']['speedup'] for n in names]
        result['groups'][g] = dict(n=len(names),geomean=dict(zip(KEYS,geo)),
                change_vs_ac=geo[2]/geo[0]-1,change_vs_shape=geo[2]/geo[1]-1,
                changed_objects=sum(not objects[n]['same_object'] for n in names),
                change_with_identical_objects_fixed=st.geometric_mean(ratios)-1)
    assert (result['inputs'],len(rows),sum(checks.values()))==(1545,146,11142)
    with (args.output/'comparison.csv').open('w',encoding='utf-8-sig',newline='') as f:
        writer=csv.writer(f,lineterminator='\n')
        writer.writerow(['program','group','rounds','object_changed_vs_shape','C_ms',
                         *(k+'_ms' for k in KEYS),*(k+'_S' for k in KEYS),'change_vs_shape_pct','aligned_cv_pct'])
        writer.writerows(rows)
    text=json.dumps(result,indent=2)+'\n'
    (args.output/'summary.json').write_bytes(text.encode())
    print(text)


if __name__=='__main__':
    main()
