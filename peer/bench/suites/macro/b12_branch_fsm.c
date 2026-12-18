extern int read(void);
extern int write(int);

int classify(int v, int state) {
    if (state == 0) {
        if (v > 200 && v < 800) {
            return 1;
        }
        if (v < -200 || v > 900) {
            return 2;
        }
        return 0;
    }
    if (state == 1) {
        if (v < 0) {
            return 0;
        }
        if (v > 500) {
            return 3;
        }
        return 1;
    }
    if (state == 2) {
        if (v >= -100 && v <= 100) {
            return 0;
        }
        return 3;
    }
    if (v % 2 == 0) {
        return 1;
    }
    return 0;
}

int main0(void) {
    int n = read();
    int reps = read();
    int a[32768];
    int i = 0;
    int x = 42424;
    while (i < n) {
        x = (x * 1103 + 12345) % 1000003;
        a[i] = x % 2001 - 1000;
        i = i + 1;
    }
    int r = 0;
    int score = 0;
    while (r < reps) {
        int st = r % 4;
        i = 0;
        while (i < n) {
            int v = a[i];
            st = classify(v, st);
            if (st == 1 && v > 0) {
                score = score + v;
            } else {
                if (st == 2 || st == 3) {
                    score = score - v / 4;
                }
            }
            if (score > 1000000 || score < -1000000) {
                score = score % 100003;
            }
            i = i + 1;
        }
        r = r + 1;
    }
    write(score);
    return 0;
}
