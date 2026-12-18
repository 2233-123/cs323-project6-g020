"""Freeze all other groups in an OJ snapshot and estimate score thresholds for G020."""
import json
import argparse
from pathlib import Path


def ranks(values):
    result = {}
    leader = float("inf")
    for position, (group, v) in enumerate(sorted(values.items(), key=lambda x:-x[1]),1):
        if position == 1 or leader > v*1.01:
            leader,rank = v,position
        result[group] = rank
    return result


def points(speed, rank, eligible):
    if speed <= 1:
        return 0
    base = 4 if speed > 1.1 else 2
    return base + 1 + sum(rank*100 <= cutoff*eligible for cutoff in (10,25,40,60,80))


def thresholds(rows):
    result = {}
    for task in ('B01','B02','B03','B04','B05'):
        values = {r['group']:r['speedups'][task] for r in rows}
        adjusted = ranks(values)
        assert all(adjusted[r['group']] == r['adjusted_ranks'][task] for r in rows)
        eligible = sum(x>1 for x in values.values())
        current = values['G020']
        rank = adjusted['G020']
        def scenario(step):
            v = step/10000
            updated = {**values,'G020':v}
            return points(v, ranks(updated)['G020'], sum(x>1 for x in updated.values()))
        floors = {}
        for target in range(5,11):
            lo,hi = 10000, int(max(values.values())*11000)+10001
            while hi-lo>1:
                mid = (lo+hi)//2
                if scenario(mid) >= target:
                    hi=mid
                else:
                    lo=mid
            assert scenario(hi-1)<target<=scenario(hi)
            floors[target] = hi/10000
        result[task] = dict(current=current, eligible=eligible, adjusted=rank,
                            estimated=points(current,rank,eligible), floors=floors)
    return result


if __name__=='__main__':
    p=argparse.ArgumentParser(description=__doc__)
    p.add_argument('snapshot',type=Path)
    p.add_argument('output',type=Path)
    args=p.parse_args()
    d=json.loads(args.snapshot.read_bytes())
    items=thresholds(d['rows'])
    result=dict(snapshot=args.snapshot.name,updated_at=d['updated_at'],groups=len(d['rows']),
                estimate=sum(c['estimated'] for c in items.values()),items=items)
    print(json.dumps(result,indent=2))
    args.output.write_text(json.dumps(result,indent=2)+'\n')
