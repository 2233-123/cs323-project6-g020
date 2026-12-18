"""One-pass-at-a-time controls on the original handover compiler, not the later Fusion40."""
import sys
from pathlib import Path
sys.path.insert(0,str(Path(__file__).resolve().parents[2]/'evaluation'))
import fusion_probe

fusion_probe.CASES={
    'lag_order':('DIV','IVSR','VEC'),
    'lag_base':('DIV','IVSR'),
    'coin_change':('DIV','IVSR'),
    'life':('DIV','VEC'),
    'signal_base':('HOIST','VEC'),
    'match_dynamic':('ROTATE','IVSR'),
}

if __name__=='__main__':
    fusion_probe.main()
