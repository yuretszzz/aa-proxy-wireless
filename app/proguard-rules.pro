# JNI upcalls from libaaproxy
-keep class me.aap.aaproxy.Overlay {
    public static boolean start(int, byte[], int, int, int, int, int, int, int, int);
    public static void input(java.nio.ByteBuffer, long, boolean);
    public static void stop();
    public static void screen(int, int, int, int, int, int, int);
    public static void nav(boolean, int, int, java.lang.String, int, int, java.lang.String, int, byte[], int, java.lang.String, int, int, java.lang.String, boolean, java.lang.String, boolean, int);
}
