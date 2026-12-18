int composite[4000001];

int main0() {
    int n = read();
    int p = 2;
    while (p * p <= n) {
        if (composite[p] == 0) {
            int j = p * p;
            while (j <= n) {
                composite[j] = 1;
                j = j + p;
            }
        }
        p = p + 1;
    }
    int count = 0;
    int weight = 0;
    p = 2;
    while (p <= n) {
        if (composite[p] == 0) {
            count = count + 1;
            weight = weight + __spl_pow(p % 7, 3);
        }
        p = p + 1;
    }
    write(count);
    write(weight);
    return 0;
}
