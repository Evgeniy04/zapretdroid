# Builds hev-socks5-tunnel (MIT) as libhev-socks5-tunnel.so.
# JNI class: io.github.evgeniy04.zapretdroid.vpn.TProxy (set via APP_CFLAGS in Application.mk).
ZD_JNI_PATH := $(call my-dir)
include $(ZD_JNI_PATH)/../../../../third_party/hev-socks5-tunnel/Android.mk
