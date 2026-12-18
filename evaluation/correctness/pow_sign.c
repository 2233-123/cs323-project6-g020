int main0() {
    int x = read();
    int e = read();
    write(__spl_pow(x, e));
    write(__spl_pow(x, 0));
    write(__spl_pow(x, 1));
    write(__spl_pow(x, 3));
    write(__spl_pow(x + 1, 4));
    write(__spl_pow(2, __spl_pow(2, 3)));
    return 0;
}
