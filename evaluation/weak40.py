"""Keep the original 40 low-scoring programs fixed across all later measurements."""
from pathlib import Path
import json

ROOT = Path(__file__).resolve().parent.parent
GROUPS = {
    "queue": "bfs prefix_queue grid_flood component_fill topological",
    "scatter": "scatter_bins sparse_vote edge_relax rule_table union_grid mst distance_field",
    "chase": "components prefix_tree walk sparse",
    "exit": "fold_back shift_match open_table rectangle kmp small_sort shell_sort utf_scan",
    "variable": "rle_runs interval_union segment_filter merge_sort heap_sort quicksort sieve tiny_dot",
    "serial": "n4_hash sparse_events fsm prediction rolling_register delta_decode patch_match window_product"
}
NAMES = [n for names in GROUPS.values() for n in names.split()]


def fixed():
    data = json.loads((ROOT/'measurements/aligned-main.json').read_bytes())['cases']
    pool = {n:c for n,c in data.items() if c['group'] not in
            ('variants','general40','patterns','team_macro','transfer40')
            and 'speedup' in c['builds']['balanced']}
    selected = {n:c for n,c in pool.items() if c['builds']['balanced']['speedup'] < 1.5}
    assert len(pool)==90 and len(selected)==len(NAMES)==40 and set(selected)==set(NAMES)
    return selected


if __name__ == '__main__':
    fixed()
    print(' '.join(NAMES))
