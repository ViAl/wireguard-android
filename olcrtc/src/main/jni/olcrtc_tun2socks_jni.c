/*
 * olcrtc_tun2socks_jni.c — JNI bridge for hev-socks5-tunnel
 *
 * Package: com.wireguard.android.olcrtc
 * Class: OlcRtcVpnService
 *
 * Links against libhev-socks5-tunnel.so for tun2socks functionality.
 */

#include <jni.h>
#include <pthread.h>
#include <stdint.h>
#include <stdlib.h>
#include <android/log.h>

#include "hev-main.h"

#define TAG "OlcRtcVpnService-JNI"

/*
 * hev_socks5_tunnel_quit() busy-waits until the tunnel's event fd exists. Once the
 * tunnel has exited (or before it has initialised after a config error) that fd is
 * -1 and quit() never returns. So we track whether the tunnel is running and only
 * call quit() while it is, from a detached thread so the caller never blocks.
 * The :olcrtc process is killed after every session, so a quit() thread that loses
 * the race with a self-exiting tunnel cannot affect a later session.
 */
static pthread_mutex_t g_lock = PTHREAD_MUTEX_INITIALIZER;
static int g_running = 0;
static int g_quit_requested = 0;

static void *
quit_thread (void *arg)
{
    (void)arg;
    hev_socks5_tunnel_quit ();
    return NULL;
}

/*
 * Class:     com_wireguard_android_olcrtc_OlcRtcVpnService
 * Method:    startTun2socksNative
 * Signature: (Ljava/lang/String;I)I
 */
JNIEXPORT jint JNICALL
Java_com_wireguard_android_olcrtc_OlcRtcVpnService_startTun2socksNative(
    JNIEnv *env, jobject thiz, jstring config_path, jint tun_fd)
{
    const char *path;
    int result;

    if (config_path == NULL) {
        __android_log_print(ANDROID_LOG_ERROR, TAG,
                            "config_path is null");
        return -1;
    }

    path = (*env)->GetStringUTFChars(env, config_path, NULL);
    if (path == NULL) {
        __android_log_print(ANDROID_LOG_ERROR, TAG,
                            "Failed to get config path string");
        return -1;
    }

    __android_log_print(ANDROID_LOG_INFO, TAG,
                        "Starting tun2socks: config=%s, fd=%d", path, (int)tun_fd);

    pthread_mutex_lock(&g_lock);
    g_running = 1;
    g_quit_requested = 0;
    pthread_mutex_unlock(&g_lock);

    result = hev_socks5_tunnel_main_from_file(path, (int)tun_fd);

    pthread_mutex_lock(&g_lock);
    g_running = 0;
    pthread_mutex_unlock(&g_lock);

    (*env)->ReleaseStringUTFChars(env, config_path, path);

    __android_log_print(ANDROID_LOG_INFO, TAG,
                        "tun2socks exited: result=%d", result);

    return (jint)result;
}

/*
 * Class:     com_wireguard_android_olcrtc_OlcRtcVpnService
 * Method:    stopTun2socksNative
 * Signature: ()V
 */
JNIEXPORT void JNICALL
Java_com_wireguard_android_olcrtc_OlcRtcVpnService_stopTun2socksNative(
    JNIEnv *env, jobject thiz)
{
    pthread_t t;
    pthread_attr_t attr;

    pthread_mutex_lock(&g_lock);
    if (!g_running || g_quit_requested) {
        pthread_mutex_unlock(&g_lock);
        __android_log_print(ANDROID_LOG_INFO, TAG, "tun2socks not running, nothing to stop");
        return;
    }
    g_quit_requested = 1;
    pthread_mutex_unlock(&g_lock);

    __android_log_print(ANDROID_LOG_INFO, TAG, "Stopping tun2socks");
    pthread_attr_init(&attr);
    pthread_attr_setdetachstate(&attr, PTHREAD_CREATE_DETACHED);
    if (pthread_create(&t, &attr, quit_thread, NULL) != 0) {
        __android_log_print(ANDROID_LOG_ERROR, TAG, "Failed to start quit thread");
    }
    pthread_attr_destroy(&attr);
}

/*
 * Class:     com_wireguard_android_olcrtc_OlcRtcVpnService
 * Method:    getTun2socksStatsNative
 * Signature: ()[J
 *
 * Returns a long array: [tx_packets, tx_bytes, rx_packets, rx_bytes]
 */
JNIEXPORT jlongArray JNICALL
Java_com_wireguard_android_olcrtc_OlcRtcVpnService_getTun2socksStatsNative(
    JNIEnv *env, jobject thiz)
{
    size_t tx_packets = 0, tx_bytes = 0, rx_packets = 0, rx_bytes = 0;
    jlong stats[4];
    jlongArray result;

    hev_socks5_tunnel_stats(&tx_packets, &tx_bytes, &rx_packets, &rx_bytes);

    stats[0] = (jlong)tx_packets;
    stats[1] = (jlong)tx_bytes;
    stats[2] = (jlong)rx_packets;
    stats[3] = (jlong)rx_bytes;

    result = (*env)->NewLongArray(env, 4);
    if (result != NULL) {
        (*env)->SetLongArrayRegion(env, result, 0, 4, stats);
    }

    return result;
}
