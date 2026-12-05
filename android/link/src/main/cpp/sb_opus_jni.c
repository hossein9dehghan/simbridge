/* dev.simbridge.link.audio.OpusNative. Every length is checked before anything is copied, so that no call leaves a Java
 * exception behind; refused calls return a negative number. Java memory is copied, never held. */
#include <jni.h>

#include "sb_opus.h"

#if defined(__BYTE_ORDER__) && __BYTE_ORDER__ != __ORDER_LITTLE_ENDIAN__
#error "PCM is little-endian on the wire and is copied as it is"
#endif

#define NAME(method) Java_dev_simbridge_link_audio_OpusNative_##method
#define UNUSED(x) (void)(x)

static void *state(JNIEnv *env, jobject buffer, size_t *size) {
    jlong capacity;
    void *memory;
    if (buffer == NULL) return NULL;
    memory = (*env)->GetDirectBufferAddress(env, buffer);
    capacity = (*env)->GetDirectBufferCapacity(env, buffer);
    if (memory == NULL || capacity <= 0) return NULL;
    *size = (size_t)capacity;
    return memory;
}

static int is(JNIEnv *env, jbyteArray array, jsize length) { return array != NULL && (*env)->GetArrayLength(env, array) == length; }

JNIEXPORT jint JNICALL NAME(encoderBytes)(JNIEnv *env, jclass type) {
    UNUSED(env), UNUSED(type);
    return sb_encoder_bytes();
}

JNIEXPORT jint JNICALL NAME(decoderBytes)(JNIEnv *env, jclass type) {
    UNUSED(env), UNUSED(type);
    return sb_decoder_bytes();
}

JNIEXPORT jint JNICALL NAME(encoderReset)(JNIEnv *env, jclass type, jobject buffer) {
    size_t size = 0;
    void *memory = state(env, buffer, &size);
    UNUSED(type);
    return memory == NULL ? SB_REFUSED : sb_encoder_reset(memory, size);
}

JNIEXPORT jint JNICALL NAME(decoderReset)(JNIEnv *env, jclass type, jobject buffer) {
    size_t size = 0;
    void *memory = state(env, buffer, &size);
    UNUSED(type);
    return memory == NULL ? SB_REFUSED : sb_decoder_reset(memory, size);
}

/* pcm: 640 bytes; out: 1275 bytes. The length of the packet. */
JNIEXPORT jint JNICALL NAME(encode)(JNIEnv *env, jclass type, jobject buffer, jbyteArray pcm, jbyteArray out) {
    int16_t samples[SB_SAMPLES];
    uint8_t packet[SB_PACKET_BYTES];
    size_t size = 0;
    int length;
    void *memory = state(env, buffer, &size);
    UNUSED(type);
    if (memory == NULL || !is(env, pcm, SB_PCM_BYTES) || !is(env, out, SB_PACKET_BYTES)) return SB_REFUSED;
    (*env)->GetByteArrayRegion(env, pcm, 0, SB_PCM_BYTES, (jbyte *)samples);
    length = sb_encode(memory, size, samples, packet);
    if (length > 0) (*env)->SetByteArrayRegion(env, out, 0, length, (const jbyte *)packet);
    return length;
}

/* packet: 1 to 1275 bytes, or null for one that never arrived; pcm: 640 bytes. 320, or negative with pcm unchanged. */
JNIEXPORT jint JNICALL NAME(decode)(JNIEnv *env, jclass type, jobject buffer, jbyteArray packet, jbyteArray pcm) {
    int16_t samples[SB_SAMPLES];
    uint8_t bytes[SB_PACKET_BYTES];
    size_t size = 0;
    jsize length = 0;
    int count;
    void *memory = state(env, buffer, &size);
    UNUSED(type);
    if (memory == NULL || !is(env, pcm, SB_PCM_BYTES)) return SB_REFUSED;
    if (packet != NULL) {
        length = (*env)->GetArrayLength(env, packet);
        if (length < 1 || length > SB_PACKET_BYTES) return SB_REFUSED;
        (*env)->GetByteArrayRegion(env, packet, 0, length, (jbyte *)bytes);
    }
    count = sb_decode(memory, size, packet == NULL ? NULL : bytes, (int)length, samples);
    if (count == SB_SAMPLES) (*env)->SetByteArrayRegion(env, pcm, 0, SB_PCM_BYTES, (const jbyte *)samples);
    return count;
}
