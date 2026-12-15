package sample;

public class Verify {
    public static void main(String[] args) throws Exception {
        if (!Platform.class.getMethod("answer").invoke(null).equals(17)) throw new AssertionError();
    }
}
