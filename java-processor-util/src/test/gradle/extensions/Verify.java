package sample;

public class Verify {
    public static void main(String[] args) throws Exception {
        if (!Base.class.getMethod("answer").invoke(null).equals(42)) throw new AssertionError();
    }
}
