package me.hyunseob.droidpod;

/** The few assertions the plain-JVM tests need; they run without a test framework. */
public final class Check {
    static int failures;
    static int checks;

    public static void that(boolean ok, String what) {
        checks++;
        if (!ok) {
            failures++;
            System.out.println("FAIL: " + what);
        }
    }

    public static void eq(Object want, Object got, String what) {
        that(want == null ? got == null : want.equals(got), what + ": want " + want + ", got " + got);
    }
}
