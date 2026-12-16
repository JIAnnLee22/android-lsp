package sample.app;

public final class Library {
    public static R.id staleReturn() { return new R.id(); }
    public static String keep() { return "retained"; }
}
