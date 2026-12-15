package sample;

public class Verify {
    public static void main(String[] args) {
        if (Base.GENERATED != Generated.class) throw new AssertionError();
    }
}
