"""Sensitivity only: how much of the original runtime would need each measured improvement?"""
import argparse
import csv
import json
from pathlib import Path
from fixed29 import B04, ROOT
from score_targets import thresholds

DATA=ROOT/'measurements'


def main():
    ap=argparse.ArgumentParser(description=__doc__)
    ap.add_argument('output',type=Path)
    args=ap.parse_args()
    args.output.mkdir(parents=True,exist_ok=True)
    cases=json.loads((DATA/'stream-main.json').read_bytes())['cases']
    trials=json.loads((DATA/'stream-repeat.json').read_bytes())['cases']
    original=json.loads((DATA/'hypotheses/handover.json').read_bytes())['cases']
    snapshot=json.loads((DATA/'oj-20261218-203557.json').read_bytes())
    target=thresholds(snapshot['rows'])['B04']
    with (DATA/'hypotheses/candidates.csv').open(encoding='utf-8-sig') as f:
        selected={r[2]:float(r[8]) for r in list(csv.reader(f))[1:]
                  if r[0]=='peer' and r[1]=='B04' and float(r[8])<=1.15}
    assert set(selected)==set(B04)
    current=target['current']
    result=[]
    for n in B04:
        c=cases[n]
        assert all(original[n][k]==c[k] for k in ('inputs','answers','source_sha256'))
        ac,guard,new=[c['builds'][k]['speedup'] for k in ('balanced','guard40','stream40')]
        ratio=new/ac
        # Other costs stay unchanged. A fraction above 100% could not reach this tier on its own.
        speed_ratio=trials[n]['builds']['stream40']['speedup']/trials[n]['builds']['guard40']['speedup']
        for tier in (6,7):
            threshold=target['floors'][tier]
            fraction=(1-current/threshold)/(1-1/ratio) if ratio>1 else float('inf')
            needed=round(100*fraction,2) if fraction<=1 else 'unreachable'
            result.append([n,selected[n],round(ac,5),round(guard,5),round(new,5),round(100*(ratio-1),2),
                round(100*(speed_ratio-1),2),tier,threshold,round((threshold/current-1)*100,2),needed])
    with (args.output/'scenarios.csv').open('w',encoding='utf-8-sig',newline='') as f:
        writer=csv.writer(f,lineterminator='\n')
        writer.writerow(['proxy','previous_distance','AC','Guard40','Stream40','change_vs_AC_pct',
                         'repeat_vs_Guard40_pct','tier','threshold','needed_change_pct','required_share_pct'])
        writer.writerows(result)
    for row in result:
        print(*row)


if __name__=='__main__':
    main()
