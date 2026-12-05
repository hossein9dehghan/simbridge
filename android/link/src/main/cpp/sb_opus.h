/* Opus as audio.md wants it: 16 kHz mono, 20 ms, VOIP, 24 kbit/s constrained VBR, no FEC, no DTX.
 *
 * A state is plain memory of the caller, with no pointer to it kept here: nothing to free and nothing to use after that.
 * Every function refuses (negative) what does not fit. One thread at a time per state. */
#ifndef SIMBRIDGE_OPUS_H
#define SIMBRIDGE_OPUS_H

#include <stddef.h>
#include <stdint.h>

enum {
    SB_SAMPLES = 320,      /* 20 ms */
    SB_PCM_BYTES = 640,
    SB_PACKET_BYTES = 1275 /* the largest packet */
};

enum { SB_REFUSED = -100 };

int sb_encoder_bytes(void);
int sb_decoder_bytes(void);

/* Makes or remakes a state in `size` bytes at `memory` (8-byte aligned). 0 when done. */
int sb_encoder_reset(void *memory, size_t size);
int sb_decoder_reset(void *memory, size_t size);

/* The length of the packet, 1 to SB_PACKET_BYTES. */
int sb_encode(void *memory, size_t size, const int16_t pcm[SB_SAMPLES], uint8_t packet[SB_PACKET_BYTES]);

/* SB_SAMPLES, always; or negative when the packet is not 20 ms of sound: the state is then as before, unless the packet
 * was broken inside. `packet` NULL: one that never arrived. */
int sb_decode(void *memory, size_t size, const uint8_t *packet, int length, int16_t pcm[SB_SAMPLES]);

const char *sb_version(void);

#endif
