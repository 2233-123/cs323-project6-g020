extern int read(void);
extern int write(int);
int g_state;
int g_hist[64];

int step_state(int x) {
    int t = g_state;
    int k = 0;
    while (k < 4) {
        int a = (t * 3 + x + k) % 10007;
        int b = (a * 5 + x * 2 + 7) % 10007;
        int c = (b + a + k * 11) % 10007;
        int idx = (c % 64 + 64) % 64;
        g_hist[idx] = g_hist[idx] + 1;
        if (c < 0) {
            c = c + 10007;
        }
        if (c > 5000) {
            c = c - 17;
        } else {
            c = c + 23;
        }
        if (a > b) {
            t = (c + a - b) % 10007;
        } else {
            t = (c + b - a + 3) % 10007;
        }
        k = k + 1;
    }
    g_state = t;
    return g_state;
}

int main0(void) {
    int n = read();
    int i = 0;
    int acc = 0;
    int last = 0;
    while (i < n) {
        last = step_state(i + 1);
        acc = (acc + last) % 1000003;
        i = i + 1;
    }
    write(acc);
    write(last);
    return 0;
}
