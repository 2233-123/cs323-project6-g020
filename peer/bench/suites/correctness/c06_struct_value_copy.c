extern int read(void);
extern int write(int);

struct Pair {
    int a;
    int b;
};

struct Pair make_pair(int x, int y) {
    struct Pair p;
    p.a = x;
    p.b = y;
    return p;
}

struct Pair mutate_copy(struct Pair p, int d) {
    p.a = p.a + d;
    p.b = p.b - d;
    return p;
}

int main0(void) {
    int n = read();
    struct Pair arr[32];
    int i = 0;
    while (i < n) {
        struct Pair orig = make_pair(i * 5, i * 2 + 1);
        struct Pair mod = mutate_copy(orig, 3);
        arr[i].a = orig.a + mod.a;
        arr[i].b = orig.b * 2 + mod.b;
        i = i + 1;
    }
    int sum = 0;
    i = 0;
    while (i < n) {
        sum = sum + arr[i].a - arr[i].b;
        i = i + 1;
    }
    write(sum);
    return 0;
}
