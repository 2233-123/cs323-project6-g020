extern int read(void);
extern int write(int);
int g_calls;

int bump(int x) {
    g_calls = g_calls + 1;
    return x > 0;
}

int main0(void) {
    int n = read();
    int a[64];
    int i = 0;
    while (i < n) {
        a[i] = i - 3;
        i = i + 1;
    }
    int hits = 0;
    i = 0;
    while (i <= n + 4) {
        if (i < n && a[i] > 0) {
            hits = hits + a[i];
        }
        if (i >= n || bump(a[i])) {
            hits = hits + 1;
        }
        if (i < n && a[i] != 0 && (100 / a[i]) > 10) {
            hits = hits + 7;
        }
        i = i + 1;
    }
    write(hits);
    write(g_calls);
    return 0;
}
