extern int read(void);
extern int write(int);

int fir_and_dot(int src[32768], int dst[32768], int w[32768], int n) {
    int i = 2;
    while (i < n - 2) {
        int acc = src[i - 2] + src[i - 1] * 2 + src[i] * 4 + src[i + 1] * 2 + src[i + 2];
        int val = acc / 10;
        if (val > 500) {
            val = 500;
        } else {
            if (val < -500) {
                val = -500;
            }
        }
        dst[i] = val;
        i = i + 1;
    }
    int dot = 0;
    i = 2;
    while (i < n - 2) {
        dot = (dot + dst[i] * w[i]) % 1000003;
        i = i + 1;
    }
    return dot;
}

int main0(void) {
    int n = read();
    int reps = read();
    int src[32768];
    int dst[32768];
    int w[32768];
    int i = 0;
    int x = 19283;
    while (i < n) {
        x = (x * 1103 + 12345) % 1000003;
        src[i] = x % 1201 - 600;
        x = (x * 7919 + 104729) % 1000003;
        w[i] = x % 21 - 10;
        dst[i] = 0;
        i = i + 1;
    }
    int total = 0;
    int r = 0;
    while (r < reps) {
        int d = fir_and_dot(src, dst, w, n);
        total = (total + d) % 1000003;
        if (n > 4) {
            src[2] = (src[2] + d) % 500;
        }
        r = r + 1;
    }
    write(total);
    return 0;
}
