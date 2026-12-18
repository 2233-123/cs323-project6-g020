extern int read(void);
extern int write(int);
int arr[131072];
int tmp[131072];

int msort(int l, int r) {
    if (r - l <= 1) {
        return 0;
    }
    int m = l + (r - l) / 2;
    msort(l, m);
    msort(m, r);
    int i = l;
    int j = m;
    int k = l;
    while (i < m && j < r) {
        if (arr[i] <= arr[j]) {
            tmp[k] = arr[i];
            i = i + 1;
        } else {
            tmp[k] = arr[j];
            j = j + 1;
        }
        k = k + 1;
    }
    while (i < m) {
        tmp[k] = arr[i];
        i = i + 1;
        k = k + 1;
    }
    while (j < r) {
        tmp[k] = arr[j];
        j = j + 1;
        k = k + 1;
    }
    k = l;
    while (k < r) {
        arr[k] = tmp[k];
        k = k + 1;
    }
    return 0;
}

int main0(void) {
    int n = read();
    int seed = read();
    int reps = read();
    int r = 0;
    int chk = 0;
    int x = seed;
    while (r < reps) {
        int i = 0;
        while (i < n) {
            x = (x * 1103 + 12345) % 1000003;
            arr[i] = x - 500000;
            i = i + 1;
        }
        msort(0, n);
        i = 0;
        while (i < n) {
            chk = (chk * 131 + arr[i]) % 1000003;
            i = i + 1;
        }
        r = r + 1;
    }
    write(chk);
    return 0;
}
