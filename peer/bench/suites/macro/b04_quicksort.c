extern int read(void);
extern int write(int);

int qsort_rec(int a[131072], int lo, int hi) {
    if (lo >= hi) {
        return 0;
    }
    int mid = lo + (hi - lo) / 2;
    int pivot = a[mid];
    int i = lo;
    int j = hi;
    while (i <= j) {
        while (a[i] < pivot) {
            i = i + 1;
        }
        while (a[j] > pivot) {
            j = j - 1;
        }
        if (i <= j) {
            int tmp = a[i];
            a[i] = a[j];
            a[j] = tmp;
            i = i + 1;
            j = j - 1;
        }
    }
    if (lo < j) {
        qsort_rec(a, lo, j);
    }
    if (i < hi) {
        qsort_rec(a, i, hi);
    }
    return 0;
}

int main0(void) {
    int n = read();
    int seed = read();
    int reps = read();
    int a[131072];
    int r = 0;
    int chk = 0;
    int x = seed;
    while (r < reps) {
        int i = 0;
        while (i < n) {
            x = (x * 1103 + 12345) % 1000003;
            a[i] = x - 500000;
            i = i + 1;
        }
        if (n > 1) {
            qsort_rec(a, 0, n - 1);
        }
        i = 0;
        while (i < n) {
            chk = (chk * 131 + a[i]) % 1000003;
            i = i + 1;
        }
        r = r + 1;
    }
    write(chk);
    return 0;
}
