#include "COpus.h"
#include "opus.h"
#include <stddef.h>

#define ENCODER(p) ((OpusEncoder *)(p))
#define DECODER(p) ((OpusDecoder *)(p))

enum { RATE = 16000 };

sb_opus_encoder *sb_opus_encoder_create(int32_t bitrate) {
    int error = OPUS_OK;
    OpusEncoder *encoder = opus_encoder_create(RATE, 1, OPUS_APPLICATION_VOIP, &error);
    if (encoder == NULL) return NULL;
    /* audio.md: constrained VBR, no FEC and no DTX. */
    int ok = opus_encoder_ctl(encoder, OPUS_SET_BITRATE(bitrate)) == OPUS_OK
        && opus_encoder_ctl(encoder, OPUS_SET_VBR(1)) == OPUS_OK
        && opus_encoder_ctl(encoder, OPUS_SET_VBR_CONSTRAINT(1)) == OPUS_OK
        && opus_encoder_ctl(encoder, OPUS_SET_INBAND_FEC(0)) == OPUS_OK
        && opus_encoder_ctl(encoder, OPUS_SET_DTX(0)) == OPUS_OK
        && opus_encoder_ctl(encoder, OPUS_SET_LSB_DEPTH(16)) == OPUS_OK;
    if (!ok) {
        opus_encoder_destroy(encoder);
        return NULL;
    }
    return (sb_opus_encoder *)encoder;
}

void sb_opus_encoder_destroy(sb_opus_encoder *encoder) { opus_encoder_destroy(ENCODER(encoder)); }
void sb_opus_encoder_reset(sb_opus_encoder *encoder) { opus_encoder_ctl(ENCODER(encoder), OPUS_RESET_STATE); }

int32_t sb_opus_encode(sb_opus_encoder *encoder, const int16_t *samples, int32_t count, uint8_t *packet, int32_t capacity) {
    return opus_encode(ENCODER(encoder), samples, count, packet, capacity);
}

int32_t sb_opus_encoder_lookahead(sb_opus_encoder *encoder) {
    opus_int32 lookahead = 0;
    opus_encoder_ctl(ENCODER(encoder), OPUS_GET_LOOKAHEAD(&lookahead));
    return lookahead;
}

sb_opus_decoder *sb_opus_decoder_create(void) {
    int error = OPUS_OK;
    return (sb_opus_decoder *)opus_decoder_create(RATE, 1, &error);
}

void sb_opus_decoder_destroy(sb_opus_decoder *decoder) { opus_decoder_destroy(DECODER(decoder)); }

int32_t sb_opus_packet_samples(const uint8_t *packet, int32_t length) {
    if (packet == NULL || length < 1) return OPUS_INVALID_PACKET;
    return opus_packet_get_nb_samples(packet, length, RATE);
}

int32_t sb_opus_decode(sb_opus_decoder *decoder, const uint8_t *packet, int32_t length, int16_t *samples, int32_t count) {
    /* An empty packet means "lost" to libopus. */
    if (packet == NULL || length < 1) return OPUS_INVALID_PACKET;
    return opus_decode(DECODER(decoder), packet, length, samples, count, 0);
}

int32_t sb_opus_conceal(sb_opus_decoder *decoder, int16_t *samples, int32_t count) {
    return opus_decode(DECODER(decoder), NULL, 0, samples, count, 0);
}

const char *sb_opus_version(void) { return opus_get_version_string(); }
