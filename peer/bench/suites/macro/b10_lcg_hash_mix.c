extern int read(void);
extern int write(int);
int main0(void) {
    int n = read();
    int seed = read();
    int i = 0;
    int x = seed;
    int y = seed * 3 + 7;
    int total = 0;
    while (i < n) {
        x = (x * 17 + i % 97 + 13) % 100003;
        y = (y * 31 + x / 7 + i % 29) % 100019;
        if (x % 3 == 0) {
            total = (total + x + y) % 1000003;
        } else {
            total = (total + x) % 1000003;
        }
        i = i + 1;
    }
    write(total);
    return 0;
}
