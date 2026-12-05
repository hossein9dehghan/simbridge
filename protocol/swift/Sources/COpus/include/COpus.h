/* The part of libopus that SimBridge uses: 16 kHz mono, 20 ms, VOIP. Swift cannot call opus_encoder_ctl (variadic). */
#ifndef SIMBRIDGE_COPUS_H
#define SIMBRIDGE_COPUS_H

#include <stdint.h>

typedef struct sb_opus_encoder sb_opus_encoder;
typedef struct sb_opus_decoder sb_opus_decoder;

/* NULL when out of memory. */
sb_opus_encoder *sb_opus_encoder_create(int32_t bitrate);
void sb_opus_encoder_destroy(sb_opus_encoder *encoder);
void sb_opus_encoder_reset(sb_opus_encoder *encoder);
/* `count` samples; the length of the packet, or negative. */
int32_t sb_opus_encode(sb_opus_encoder *encoder, const int16_t *samples, int32_t count, uint8_t *packet, int32_t capacity);
/* Samples at 16 kHz by which the encoder delays the sound. */
int32_t sb_opus_encoder_lookahead(sb_opus_encoder *encoder);

sb_opus_decoder *sb_opus_decoder_create(void);
void sb_opus_decoder_destroy(sb_opus_decoder *decoder);
/* Samples at 16 kHz that the packet says it holds, or negative when it is no packet. */
int32_t sb_opus_packet_samples(const uint8_t *packet, int32_t length);
/* The number of samples, or negative. */
int32_t sb_opus_decode(sb_opus_decoder *decoder, const uint8_t *packet, int32_t length, int16_t *samples, int32_t count);
/* One that never arrived. */
int32_t sb_opus_conceal(sb_opus_decoder *decoder, int16_t *samples, int32_t count);

const char *sb_opus_version(void);

#endif
