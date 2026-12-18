"""Cohorts are frozen from Guard40. Keep B04 lookalikes separate, even when they overlap."""
from pathlib import Path
import json
from weak40 import fixed, NAMES, ROOT

B04 = ('segment_filter', 'merge_sort', 'shift_match')
OTHER = ('ragged_sum','merge_streams','guarded_run','cold_stop','pop_runs')


def fixed29():
    previous=json.loads((ROOT/'measurements/guard-main.json').read_bytes())['cases']
    objects=json.loads((ROOT/'measurements/guard-objects.json').read_bytes())
    origin=fixed()
    selected=[]
    for n in NAMES:
        builds=previous[n]['builds']
        same=builds['aligned40']['ir_sha256']==builds['guard40']['ir_sha256']
        assert origin[n]['source_sha256']==previous[n]['source_sha256']
        assert objects[n]['same_ir']==same
        if objects[n]['same_object']:
            selected.append(n)
    assert len(selected)==29 and set(B04).intersection(selected)=={'merge_sort'}
    return selected


if __name__=='__main__':
    print(*fixed29())
