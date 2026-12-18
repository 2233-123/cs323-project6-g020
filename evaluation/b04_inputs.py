"""Keep code fixed and vary the merge order, imbalance, run length and row lengths."""
from vary_inputs import main

MERGES=[[32765,32767,101,x] for x in (-300000,0,300000)]
MERGES += [[1024,32767,160,0],[32765,1024,160,0]]
RUNS=[[32765,220,k] for k in (0,6,14,25,32)]
ROWS=[[16381,380,k] for k in (1,2,5,9)]


if __name__=='__main__':
    main({'merge_limits': MERGES, 'merge_tails': MERGES, 'merge_reverse': MERGES,
          'cut_inner': RUNS, 'cut_outer': RUNS, 'cut_order': RUNS, 'rows_end': ROWS, 'rows_local': ROWS})
