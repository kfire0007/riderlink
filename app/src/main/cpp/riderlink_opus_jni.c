/*
 * JNI wrapper for libopus (spec B2): one encoder or decoder per handle, 16 kHz mono, 20 ms frames.
 * Called from NativeOpus.kt. Each handle is confined to one thread by the Kotlin side.
 */
#include <jni.h>
#include <stdint.h>
#include <opus.h>

#define SAMPLE_RATE 16000
#define FRAME 320
#define MAX_PACKET 1276 /* libopus's largest single-frame packet */

JNIEXPORT jlong JNICALL
Java_com_riderlink_intercom_audio_NativeOpus_encoderCreate(JNIEnv *env, jclass cls,
                                                           jint bitrate, jint complexity, jint lossPercent) {
    int err = 0;
    OpusEncoder *enc = opus_encoder_create(SAMPLE_RATE, 1, OPUS_APPLICATION_VOIP, &err);
    if (err != OPUS_OK || !enc) return 0;
    opus_encoder_ctl(enc, OPUS_SET_BITRATE(bitrate));
    opus_encoder_ctl(enc, OPUS_SET_COMPLEXITY(complexity));
    opus_encoder_ctl(enc, OPUS_SET_SIGNAL(OPUS_SIGNAL_VOICE));
    /* Always wideband: left to itself libopus may drop to narrow or medium band. */
    opus_encoder_ctl(enc, OPUS_SET_BANDWIDTH(OPUS_BANDWIDTH_WIDEBAND));
    /* In-band FEC lets a receiver rebuild one lost frame from the next packet. */
    opus_encoder_ctl(enc, OPUS_SET_INBAND_FEC(1));
    opus_encoder_ctl(enc, OPUS_SET_PACKET_LOSS_PERC(lossPercent));
    /* RiderLink skips silent frames itself (the speech detector), so no DTX. */
    opus_encoder_ctl(enc, OPUS_SET_DTX(0));
    return (jlong)(intptr_t)enc;
}

JNIEXPORT void JNICALL
Java_com_riderlink_intercom_audio_NativeOpus_encoderSetBitrate(JNIEnv *env, jclass cls, jlong handle, jint bitrate) {
    if (handle == 0) return;
    opus_encoder_ctl((OpusEncoder *)(intptr_t)handle, OPUS_SET_BITRATE(bitrate));
}

/* Returns the packet length, or a negative libopus error. */
JNIEXPORT jint JNICALL
Java_com_riderlink_intercom_audio_NativeOpus_encode(JNIEnv *env, jclass cls, jlong handle,
                                                    jshortArray pcm, jbyteArray out, jint outOffset, jint outCapacity) {
    if (handle == 0 || pcm == NULL || out == NULL || outOffset < 0 || outCapacity <= 0) return OPUS_BAD_ARG;
    opus_int16 in[FRAME];
    unsigned char packet[MAX_PACKET];
    (*env)->GetShortArrayRegion(env, pcm, 0, FRAME, in);
    if ((*env)->ExceptionCheck(env)) return OPUS_BAD_ARG;
    int cap = outCapacity < MAX_PACKET ? outCapacity : MAX_PACKET;
    int len = opus_encode((OpusEncoder *)(intptr_t)handle, in, FRAME, packet, cap);
    if (len > 0) {
        (*env)->SetByteArrayRegion(env, out, outOffset, len, (const jbyte *)packet);
        if ((*env)->ExceptionCheck(env)) return OPUS_BAD_ARG;
    }
    return len;
}

JNIEXPORT void JNICALL
Java_com_riderlink_intercom_audio_NativeOpus_encoderDestroy(JNIEnv *env, jclass cls, jlong handle) {
    if (handle == 0) return;
    opus_encoder_destroy((OpusEncoder *)(intptr_t)handle);
}

JNIEXPORT jlong JNICALL
Java_com_riderlink_intercom_audio_NativeOpus_decoderCreate(JNIEnv *env, jclass cls) {
    int err = 0;
    OpusDecoder *dec = opus_decoder_create(SAMPLE_RATE, 1, &err);
    if (err != OPUS_OK || !dec) return 0;
    return (jlong)(intptr_t)dec;
}

/*
 * Decodes one packet into [out] (one frame). With [fec] set, rebuilds the frame *before* this packet
 * from its in-band FEC instead. With a null [packet], conceals one lost frame. Returns the samples
 * written, or a negative libopus error.
 */
JNIEXPORT jint JNICALL
Java_com_riderlink_intercom_audio_NativeOpus_decode(JNIEnv *env, jclass cls, jlong handle,
                                                    jbyteArray packet, jint offset, jint length,
                                                    jshortArray out, jboolean fec) {
    if (handle == 0 || out == NULL) return OPUS_BAD_ARG;
    opus_int16 pcm[FRAME];
    unsigned char data[MAX_PACKET];
    int n;
    OpusDecoder *dec = (OpusDecoder *)(intptr_t)handle;
    if (packet == NULL || length <= 0) {
        n = opus_decode(dec, NULL, 0, pcm, FRAME, 0);
    } else {
        if (offset < 0 || length > MAX_PACKET) return OPUS_BAD_ARG;
        (*env)->GetByteArrayRegion(env, packet, offset, length, (jbyte *)data);
        if ((*env)->ExceptionCheck(env)) return OPUS_BAD_ARG;
        n = opus_decode(dec, data, length, pcm, FRAME, fec ? 1 : 0);
    }
    if (n > 0) {
        (*env)->SetShortArrayRegion(env, out, 0, n, pcm);
        if ((*env)->ExceptionCheck(env)) return OPUS_BAD_ARG;
    }
    return n;
}

JNIEXPORT void JNICALL
Java_com_riderlink_intercom_audio_NativeOpus_decoderDestroy(JNIEnv *env, jclass cls, jlong handle) {
    if (handle == 0) return;
    opus_decoder_destroy((OpusDecoder *)(intptr_t)handle);
}

JNIEXPORT jstring JNICALL
Java_com_riderlink_intercom_audio_NativeOpus_version(JNIEnv *env, jclass cls) {
    return (*env)->NewStringUTF(env, opus_get_version_string());
}
