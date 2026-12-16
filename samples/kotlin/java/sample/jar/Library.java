package sample.jar;

public final class Library {
    private Library() {}

    public static Box value() {
        return new Box();
    }

    public static final class Box {
        public int size() { return 42; }
        private int sizeHidden() { return -1; }
    }
}
