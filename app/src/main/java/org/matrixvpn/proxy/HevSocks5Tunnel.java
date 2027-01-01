package org.matrixvpn.proxy;

/**
 * JNI bridge for the pinned hev-socks5-tunnel 2.17.0 engine.
 * Native method names and signatures are registered by hev-jni.c.
 */
public final class HevSocks5Tunnel {
    static {
        System.loadLibrary("hev-socks5-tunnel");
    }

    public native boolean TProxyStartService(String configPath, int tunFd);
    public native boolean TProxyStopService();
    public native boolean TProxyIsRunning();
    public native long[] TProxyGetStats();
}
