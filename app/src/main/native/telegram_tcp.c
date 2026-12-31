#include <jni.h>
#include <errno.h>
#include <stddef.h>
#include <stdio.h>
#include <netinet/in.h>
#include <netinet/tcp.h>
#include <linux/sockios.h>
#include <sys/ioctl.h>
#include <sys/socket.h>

static jlongArray failure(JNIEnv *env, const char *operation, int code) {
    char detail[96];
    snprintf(detail, sizeof(detail), "%s=%d", operation, code);
    (*env)->ThrowNew(env, (*env)->FindClass(env, "java/io/IOException"), detail);
    return NULL;
}

JNIEXPORT jlongArray JNICALL
Java_com_bydcollector_collector_telegram_TelegramTcp_sample(JNIEnv *env, jobject self, jint fd, jboolean abortUnsent) {
    (void)self;
    if (abortUnsent) {
        // Only the failed POST's duplicate remains. Do not drain its unsent bytes after close.
        const struct linger stop = { .l_onoff = 1, .l_linger = 0 };
        if (setsockopt(fd, SOL_SOCKET, SO_LINGER, &stop, sizeof(stop)) < 0)
            return failure(env, "SO_LINGER errno", errno);
    }
    // DiLink denies SIOCOUTQNSD. TCP_INFO supplies the unsent subset of SIOCOUTQ.
    for (int i = 0; i < 3; ++i) {
        int before, after;
        struct tcp_info info = {0};
        socklen_t size = sizeof(info);
        if (ioctl(fd, SIOCOUTQ, &before) < 0) return failure(env, "SIOCOUTQ errno", errno);
        if (getsockopt(fd, IPPROTO_TCP, TCP_INFO, &info, &size) < 0)
            return failure(env, "TCP_INFO errno", errno);
        if (size < offsetof(struct tcp_info, tcpi_notsent_bytes) + sizeof(info.tcpi_notsent_bytes))
            return failure(env, "short TCP_INFO size", size);
        if (info.tcpi_state != TCP_ESTABLISHED && info.tcpi_state != TCP_CLOSE_WAIT)
            return failure(env, "TCP state", info.tcpi_state);
        if (ioctl(fd, SIOCOUTQ, &after) < 0) return failure(env, "SIOCOUTQ check errno", errno);
        if (before != after || after < 0 || info.tcpi_notsent_bytes > (unsigned)after ||
                (!after && info.tcpi_unacked)) continue;
        jlong values[] = { (jlong)info.tcpi_bytes_acked, after, info.tcpi_notsent_bytes };
        jlongArray result = (*env)->NewLongArray(env, 3);
        if (result) (*env)->SetLongArrayRegion(env, result, 0, 3, values);
        return result;
    }
    return failure(env, "inconsistent TCP samples", 3);
}
