"""Generate five families of equivalent SPL programs with matched inputs."""
from pathlib import Path
import json

HERE = Path(__file__).resolve().parent
OUT = HERE / "variants"

# Only the expression or loop indicated by a placeholder changes within a family.
SUM = """int main0() {
    int a[32768];
    int n = read();
    int rounds = read();
    int seed = read();
    int i = 0;
    while (i < n) {
        seed = (seed * 127 + 93) % 65521;
        a[i] = seed % 1009 - 504;
        i = i + 1;
    }
    int s = 0;
    int t = 0;
    while (t < rounds) {
        int bias = t % 19;
        i = 0;
        while (i < n) {
            int v = a[i] - bias;
            if (COND) { s = (EXPR) % 99991; }
            i = i + 1;
        }
        t = t + 1;
    }
    write(s);
    return 0;
}
"""

LOOKUP = """int keys[16384][5];
int mark[512];
int main0() {
    int n = read();
    int rounds = read();
    int width = read();
    int seed = 7;
    int i = 0;
    while (i < n) {
        int j = 0;
        while (j < 5) {
            seed = (seed * 193 + 17) % 65521;
            keys[i][j] = seed % 768 - 127;
            j = j + 1;
        }
        i = i + 1;
    }
    int total = 0;
    int t = 1;
    while (t <= rounds) {
        i = 0;
        while (i < n) {
            int j = 0;
            while (BOUND) {
                int k = keys[i][j] + t % 3;
                if (k >= 0 && k < 512 && mark[k] != t) {
                    total = total + k;
                    mark[k] = t;
                }
                j = NEXT;
            }
            i = i + 1;
        }
        t = t + 1;
    }
    write(total);
    return 0;
}
"""

DP = """int main0() {
    int a[32768];
    int n = read();
    int passes = read();
    int gap = read();
    int i = 0;
    while (i < n) {
        a[i] = (i * 53 + 7) % 100003;
        i = i + 1;
    }
    int t = 0;
    while (t < passes) {
        i = gap;
        while (i < n) {
            BODY
            i = i + 1;
        }
        t = t + 1;
    }
    int check = 0;
    i = 0;
    while (i < n) {
        check = (check * 13 + a[i]) % 1000003;
        i = i + 1;
    }
    write(check);
    return 0;
}
"""

PREFIX = """int words[24576][6];
int main0() {
    int n = read();
    int passes = read();
    int width = read();
    int i = 0;
    int seed = 19;
    while (i < n) {
        int j = 0;
        while (j < 6) {
            seed = (seed * 131 + 23) % 65521;
            words[i][j] = seed % 3;
            j = j + 1;
        }
        i = i + 1;
    }
    int sum = 0;
    int t = 0;
    while (t < passes) {
        int gap = t % 17 + 1;
        i = gap;
        while (i < n) {
            int k = 0;
            while (BOUND && PAIR) { k = NEXT; }
            sum = sum + k;
            i = i + 1;
        }
        t = t + 1;
    }
    write(sum);
    return 0;
}
"""

PAIR = """int main0() {
    int a[65536];
    int n = read();
    int repeat = read();
    int i = 0;
    while (i < n) {
        a[i] = i * 53 % 191 - 95;
        i = i + 1;
    }
    int s = 0;
    int t = 0;
    while (t < repeat) {
        int energy = 0;
        i = 0;
        while (BOUND) {
            int d = a[IDX] - a[i];
            energy = ADD;
            i = NEXT;
        }
        s = (s + energy) % 1000003;
        if (n > 0) { a[t % n] = s % 191 - 95; }
        t = t + 1;
    }
    write(s);
    return 0;
}
"""


def make():
    OUT.mkdir(exist_ok=True)
    inputs = {}
    def family(name, template, params, cases, rows):
        assert len(rows) == len({tuple(r) for r in rows}) == 10
        for suffix, values in cases.items():
            assert len(params) == len(values)
            prog = template
            for key, new in zip(params, values):
                assert prog.count(key) == 1
                prog = prog.replace(key, new)
            slug = name + "_" + suffix
            (OUT / (slug + ".spl")).write_text(prog, encoding="utf-8")
            inputs[slug] = rows

    family("signal", SUM, ("COND", "EXPR"), {
        "base": ("v > 0", "s + v"), "flipped": ("0 < v", "v + s"),
        "integer": ("v >= 1", "s + v"), "lower": ("1 <= v", "v + s"),
        "grouped": ("(v) > 0", "s + (v)"),
    }, [[n,r,37] for n,r in [(0,2),(7,3),(8,5),(31,5),(32,7),(511,2),(512,3),(513,4),(2049,7),(32767,370)]])
    family("lookup", LOOKUP, ("BOUND", "NEXT"), {
        "base": ("j < 5","j + 1"), "inclusive": ("j <= 4","j + 1"),
        "dynamic": ("j < width","j + 1"), "plus": ("j < 5","1 + j"),
        "flipped": ("5 > j","j + 1"),
    }, [[n,r,5] for n,r in [(0,1),(1,1),(2,2),(7,5),(8,3),(15,4),(33,2),(257,3),(8192,5),(16381,87)]])
    family("lag", DP, ("BODY",), {
        "base": ("a[i] = (a[i] + a[i - gap]) % 100003;",),
        "order": ("a[i] = (a[i - gap] + a[i]) % 100003;",),
        "temp": ("int z = a[i] + a[i - gap];\n            a[i] = z % 100003;",),
        "compare": ("int z = a[i] + a[i - gap];\n            if (z >= 100003) { z = z - 100003; }\n            a[i] = z;",),
        "partial": ("int x = a[i - gap];\n            a[i] = (a[i] + x) % 100003;",),
    }, [[0,1,1],[1,1,1],[7,2,1],[15,4,7],[16,4,8],[63,2,16],[257,4,31],[257,4,32],[511,2,33],[32765,350,79]])
    eq = "words[i][k] == words[i - gap][k]"
    family("match", PREFIX, ("BOUND", "PAIR", "NEXT"), {
        "base": ("k < 6",eq,"k + 1"), "inclusive": ("k <= 5",eq,"k + 1"),
        "dynamic": ("k < width",eq,"k + 1"), "plus": ("k < 6",eq,"1 + k"),
        "flipped": ("6 > k","words[i - gap][k] == words[i][k]","k + 1"),
    }, [[n,r,6] for n,r in [(0,1),(1,1),(2,2),(6,5),(7,6),(15,4),(33,2),(257,4),(4096,5),(24573,280)]])
    family("energy", PAIR, ("BOUND", "IDX", "NEXT", "ADD"), {
        "base": ("i + 1 < n","i + 1","i + 2","energy + d * d"),
        "index": ("i + 1 < n","1 + i","i + 2","energy + d * d"),
        "next": ("i + 1 < n","i + 1","2 + i","energy + d * d"),
        "test": ("1 + i < n","i + 1","i + 2","energy + d * d"),
        "flipped": ("n > i + 1","1 + i","2 + i","d * d + energy"),
    }, [[n,r] for n,r in [(0,1),(1,5),(2,5),(15,3),(16,4),(17,2),(65,2),(512,3),(513,3),(65535,390)]])
    (OUT / "inputs.json").write_text(json.dumps(inputs,indent=2)+"\n",encoding="utf-8")


if __name__ == "__main__":
    make()
