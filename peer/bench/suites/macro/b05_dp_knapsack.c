extern int read(void);
extern int write(int);
int main0(void) {
    int n = read();
    int cap = read();
    int w[1024];
    int v[1024];
    int dp[32769];
    int i = 0;
    int x = 54321;
    while (i < n) {
        x = (x * 1103 + 12345) % 100003;
        if (x < 0) {
            x = 0 - x;
        }
        w[i] = x % 47 + 3;
        x = (x * 197 + 104729) % 100003;
        if (x < 0) {
            x = 0 - x;
        }
        v[i] = x % 200 + 1;
        i = i + 1;
    }
    int j = 0;
    while (j <= cap) {
        dp[j] = 0;
        j = j + 1;
    }
    i = 0;
    while (i < n) {
        int wi = w[i];
        int vi = v[i];
        j = cap;
        while (j >= wi) {
            int cand = dp[j - wi] + vi;
            if (cand > dp[j]) {
                dp[j] = cand;
            }
            j = j - 1;
        }
        i = i + 1;
    }
    write(dp[cap]);
    return 0;
}
