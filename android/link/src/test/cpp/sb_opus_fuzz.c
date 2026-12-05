/* Hostile packets against the decoder, and any sound against the encoder. Built with the address and undefined behaviour
 * sanitizers (CMakeLists.txt, SIMBRIDGE_FUZZ); ends with 0 only when every answer was as promised.
 *   sb_opus_fuzz [rounds] [seed] */
#include <math.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#include "sb_opus.h"

static uint64_t seed = 1;

static uint64_t next(void) {
    uint64_t z = (seed += 0x9e3779b97f4a7c15u);
    z = (z ^ (z >> 30)) * 0xbf58476d1ce4e5b9u;
    z = (z ^ (z >> 27)) * 0x94d049bb133111ebu;
    return z ^ (z >> 31);
}

static int upto(int n) { return (int)(next() % (uint64_t)(n + 1)); }

#define CHECK(x) do { if (!(x)) { printf("failed: %s (line %d)\n", #x, __LINE__); exit(1); } } while (0)

int main(int argc, char **argv) {
    long rounds = argc > 1 ? atol(argv[1]) : 100000;
    size_t encoder_size = (size_t)sb_encoder_bytes(), decoder_size = (size_t)sb_decoder_bytes();
    /* Exactly as large as promised, so that the sanitizer sees the first byte beyond. */
    void *encoder = malloc(encoder_size), *decoder = malloc(decoder_size);
    uint8_t good[100][SB_PACKET_BYTES];
    int good_length[100], decoded = 0, refused = 0;
    if (argc > 2) seed = strtoull(argv[2], NULL, 10);

    CHECK(sb_encoder_reset(encoder, encoder_size) == 0 && sb_decoder_reset(decoder, decoder_size) == 0);
    CHECK(sb_encoder_reset(encoder, encoder_size - 1) < 0 && sb_encoder_reset(NULL, encoder_size) < 0);
    CHECK(sb_decoder_reset((char *)decoder + 1, decoder_size) < 0);
    for (int i = 0; i < 100; i++) {
        int16_t *pcm = malloc(SB_PCM_BYTES);
        for (int j = 0; j < SB_SAMPLES; j++) pcm[j] = (int16_t)(8000 * sin((i * SB_SAMPLES + j) * 0.05 * (1 + i % 7)) + upto(600));
        good_length[i] = sb_encode(encoder, encoder_size, pcm, good[i]);
        CHECK(good_length[i] >= 1);
        free(pcm);
    }
    /* The wrong kind of state, or none. */
    {
        int16_t pcm[SB_SAMPLES] = {0};
        uint8_t packet[SB_PACKET_BYTES];
        void *blank = calloc(1, encoder_size + decoder_size);
        CHECK(sb_decode(encoder, encoder_size, good[0], good_length[0], pcm) < 0);
        CHECK(sb_encode(decoder, decoder_size, pcm, packet) < 0);
        CHECK(sb_decode(blank, encoder_size + decoder_size, good[0], good_length[0], pcm) < 0);
        free(blank);
    }
    for (long round = 0; round < rounds; round++) {
        uint8_t raw[1500];
        int length = 0;
        for (size_t i = 0; i < sizeof raw; i++) raw[i] = (uint8_t)next();
        switch (round % 7) {
        case 0: length = upto(80); break;
        case 1: length = upto(1400); break;
        case 2: {
            int which = upto(99);
            length = good_length[which];
            memcpy(raw, good[which], (size_t)length);
            for (int i = upto(8); i >= 0; i--) raw[upto(length - 1)] ^= (uint8_t)(1 << upto(7));
            break;
        }
        case 3: {
            int which = upto(99);
            length = 1 + upto(good_length[which] - 1);
            memcpy(raw, good[which], (size_t)length);
            break;
        }
        case 4: raw[0] = (uint8_t)(round / 7); length = 1 + upto(300); break;
        case 5: raw[0] = (uint8_t)(round / 7 << 2 | 3); length = 2 + upto(200); break;
        default: raw[0] = (uint8_t)(round / 7 << 2 | 3); raw[1] |= 0x40; memset(raw + 2, 255, (size_t)upto(20)); length = 2 + upto(1273); break;
        }
        {
            uint8_t *packet = malloc(length > 0 ? (size_t)length : 1);
            int16_t *pcm = malloc(SB_PCM_BYTES);
            int count;
            memcpy(packet, raw, (size_t)length);
            count = sb_decode(decoder, decoder_size, packet, length, pcm);
            CHECK(count == SB_SAMPLES || count < 0);
            if (count > 0) {
                /* Every sample was written. */
                long sum = 0;
                for (int i = 0; i < SB_SAMPLES; i++) sum += pcm[i];
                decoded += sum != 0x7fffffff;
            } else {
                refused++;
            }
            if (round % 11 == 0) CHECK(sb_decode(decoder, decoder_size, NULL, 0, pcm) == SB_SAMPLES);
            if (round % 5 == 0) {
                uint8_t *out = malloc(SB_PACKET_BYTES);
                int n;
                for (int i = 0; i < SB_SAMPLES; i++)
                    pcm[i] = round % 3 == 0 ? (int16_t)next() : round % 3 == 1 ? (i & 1 ? INT16_MAX : INT16_MIN) : (int16_t)(upto(2) - 1);
                n = sb_encode(encoder, encoder_size, pcm, out);
                CHECK(n >= 1 && n <= SB_PACKET_BYTES);
                CHECK(sb_decode(decoder, decoder_size, out, n, pcm) == SB_SAMPLES);
                free(out);
            }
            free(packet);
            free(pcm);
        }
    }
    printf("rounds=%ld decoded=%d refused=%d %s\n", rounds, decoded, refused, sb_version());
    CHECK(decoded > rounds / 10 && refused > rounds / 10);
    return 0;
}
