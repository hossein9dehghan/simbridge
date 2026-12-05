#include "sb_opus.h"

#include <string.h>

#include "opus.h"

enum { RATE = 16000, BITRATE = 24000, HEADER = 16 };
enum { ENCODER = 0x53424531, DECODER = 0x53424431 };

/* What was left behind by someone else is not a state of ours. */
static void *body(void *memory, size_t size, size_t needed) {
    if (memory == NULL || ((uintptr_t)memory & 7) != 0 || size < needed) return NULL;
    return (unsigned char *)memory + HEADER;
}

static void *made(void *memory, size_t size, size_t needed, uint32_t kind) {
    void *state = body(memory, size, needed);
    uint32_t found;
    if (state == NULL) return NULL;
    memcpy(&found, memory, sizeof found);
    return found == kind ? state : NULL;
}

static void mark(void *memory, uint32_t kind) { memcpy(memory, &kind, sizeof kind); }

int sb_encoder_bytes(void) { return HEADER + opus_encoder_get_size(1); }
int sb_decoder_bytes(void) { return HEADER + opus_decoder_get_size(1); }

int sb_encoder_reset(void *memory, size_t size) {
    OpusEncoder *encoder = body(memory, size, (size_t)sb_encoder_bytes());
    if (encoder == NULL) return SB_REFUSED;
    mark(memory, 0);
    if (opus_encoder_init(encoder, RATE, 1, OPUS_APPLICATION_VOIP) != OPUS_OK
        || opus_encoder_ctl(encoder, OPUS_SET_BITRATE(BITRATE)) != OPUS_OK
        || opus_encoder_ctl(encoder, OPUS_SET_VBR(1)) != OPUS_OK
        || opus_encoder_ctl(encoder, OPUS_SET_VBR_CONSTRAINT(1)) != OPUS_OK
        || opus_encoder_ctl(encoder, OPUS_SET_INBAND_FEC(0)) != OPUS_OK
        || opus_encoder_ctl(encoder, OPUS_SET_DTX(0)) != OPUS_OK
        || opus_encoder_ctl(encoder, OPUS_SET_LSB_DEPTH(16)) != OPUS_OK) return SB_REFUSED;
    mark(memory, ENCODER);
    return 0;
}

int sb_decoder_reset(void *memory, size_t size) {
    OpusDecoder *decoder = body(memory, size, (size_t)sb_decoder_bytes());
    if (decoder == NULL) return SB_REFUSED;
    mark(memory, 0);
    if (opus_decoder_init(decoder, RATE, 1) != OPUS_OK) return SB_REFUSED;
    mark(memory, DECODER);
    return 0;
}

int sb_encode(void *memory, size_t size, const int16_t pcm[SB_SAMPLES], uint8_t packet[SB_PACKET_BYTES]) {
    OpusEncoder *encoder = made(memory, size, (size_t)sb_encoder_bytes(), ENCODER);
    int length;
    if (encoder == NULL || pcm == NULL || packet == NULL) return SB_REFUSED;
    length = opus_encode(encoder, pcm, SB_SAMPLES, packet, SB_PACKET_BYTES);
    return length >= 1 && length <= SB_PACKET_BYTES ? length : SB_REFUSED;
}

int sb_decode(void *memory, size_t size, const uint8_t *packet, int length, int16_t pcm[SB_SAMPLES]) {
    OpusDecoder *decoder = made(memory, size, (size_t)sb_decoder_bytes(), DECODER);
    if (decoder == NULL || pcm == NULL) return SB_REFUSED;
    if (packet == NULL) {
        length = 0;
    } else if (length < 1 || length > SB_PACKET_BYTES || opus_packet_get_nb_samples(packet, length, RATE) != SB_SAMPLES) {
        return SB_REFUSED; /* audio.md: one frame is 20 ms. An empty packet would mean "lost" to libopus. */
    }
    return opus_decode(decoder, packet, length, pcm, SB_SAMPLES, 0) == SB_SAMPLES ? SB_SAMPLES : SB_REFUSED;
}

const char *sb_version(void) { return opus_get_version_string(); }
