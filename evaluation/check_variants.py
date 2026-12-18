from pathlib import Path
import json, sys, statistics
def check_report(path):
    d=json.loads(Path(path).read_bytes())
    groups={}
    for n,c in d["cases"].items():
        if c['group']!='variants':
            continue
        prefix=n.split('_')[0]
        assert len(c['inputs'])==len(c['answers'])==10 and not c['ubsan_failures'],n
        assert all(not b['errors'] for b in c['builds'].values()), n
        groups.setdefault(prefix,[]).append(n)
        for k,b in c['builds'].items():
            if d['rounds']:
                c_times,prog_times=zip(*b['cpu_us_c_spl'])
                assert len(c_times)==d['rounds']
                assert abs(statistics.mean(c_times)/statistics.mean(prog_times)-b['speedup'])<1e-8
    assert len(groups)==5
    for group,ns in groups.items():
        assert len(ns)==5,group
        a=d['cases'][group+'_base']
        for n in ns:
            b=d['cases'][n]
            assert a['inputs']==b['inputs'] and a['answers']==b['answers'],n
        print(group, "5 equivalent forms, 10 inputs each, all builds correct")
if __name__=='__main__':
    for p in sys.argv[1:]:
        check_report(p)
