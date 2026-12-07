package io.github.evgeniy04.zapretdroid.vpn

/** JNI bridge to hev-socks5-tunnel (built with PKGNAME=io/github/evgeniy04/zapretdroid/vpn, CLSNAME=TProxy). */
object TProxy {
    init {
        System.loadLibrary("hev-socks5-tunnel")
    }

    external fun TProxyStartService(configPath: String, fd: Int): Boolean
    external fun TProxyStopService(): Boolean
    external fun TProxyIsRunning(): Boolean
    external fun TProxyGetStats(): LongArray
}
